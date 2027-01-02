// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.os.*
import org.json.JSONObject
import java.util.UUID

/**
 * Bound audio host. Messenger provides Binder caller UID and client-death tracking. It is also the
 * "Hey Taku" listener's microphone foreground service ([WakeController]) while that is armed.
 */
class AudioEngineService : Service(), LiveVideoHost {
    private companion object {
        const val LIVE_LISTENING="Listening · speak to continue, or end here"
        /** How long a Live Talk foreground promotion waits for its session to open before it is released. */
        const val PROMOTION_GRACE_MS=30_000L
        const val WAKE_CHANNEL="audio-wake"
        /** Microphone for listening; media playback too, so a Live call's foreground and this one never add a type mid-run. */
        const val WAKE_TYPES=android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
    }
    private val main = Handler(Looper.getMainLooper())
    private val clients = mutableMapOf<IBinder, Pair<String,IBinder.DeathRecipient>>()
    /** One HTTP client for every Live connection: DNS cache, pool and TLS resumption survive between sessions. */
    @Volatile private var liveHttpCreated = false
    private val liveHttp by lazy { liveHttpCreated = true; LiveConnectHttp.sharedClient() }
    private val runtime = AudioRuntime(clock={SystemClock.elapsedRealtime()}) { request ->
        when (request.purpose) {
            "LIVE_TALK" -> when (request.profileId) {
                // Read from the subscribed audio settings on every check: no I/O, and a change applies at once.
                AudioProfiles.LIVE_GEMINI -> GeminiLiveDriver(this, request, liveHttp, LiveConnectCue(this),
                    allowLockedRead = { AudioSettings.allowLockedReads(config) })
                AudioProfiles.LIVE_GROK -> GrokLiveDriver(this, request, liveHttp, LiveConnectCue(this),
                    allowLockedRead = { AudioSettings.allowLockedReads(config) })
                AudioProfiles.LIVE_MOSS -> MossLiveDriver(this, request, liveHttp, LiveConnectCue(this),
                    allowLockedRead = { AudioSettings.allowLockedReads(config) },
                    screenshotsAllowed = { screenshotsAllowed() },
                    // Read now, off this thread, so a share's first frame already knows the protected apps.
                    screenMask = LiveScreenPolicySource.of(this).let { policy -> policy.prefetch(); { policy.reason() } })
                AudioProfiles.LIVE_SKYDIVE -> SkydiveDriver(this, request, livePhone(),
                    AudioSettings.skydiveAuthorization(config) ?: throw AudioFailure("PROVIDER_NOT_CONFIGURED", "Sign in to ChatGPT in Settings"),
                    { org.agentos.audio.realtime.LiveRtcBinding.transport(this) }, ::sharedPixels)
                AudioProfiles.LIVE_QWEN -> QwenOmniDriver(this, request, livePhone(), liveHttp, MirroredScreen::jpeg)
                AudioProfiles.LIVE_LOCAL -> localDriver(request)
                else -> throw AudioFailure("UNSUPPORTED_PROFILE", "Choose a Live Talk provider")
            }
            "SPEAK" -> KokoroDriver(this, request)
            "MEDIA_TRANSLATE" -> MediaTranslationDriver(this, request)
            "CALL_TRANSLATE" -> CallTranslationDriver(this, request)
            else -> if (request.profileId == "fal-whisper") WhisperDictationDriver(this, request) else ZipformerDriver(this, request)
        }
    }
    private fun livePhone()=LivePhone(
        speech={KokoroLiveSpeech(ModelResources.root(this),::readingVoice)},
        screen={MirroredScreen(this)},
        screenBlocked=LiveScreenPolicySource.of(this,foregroundMs=0).let{policy->policy.prefetch();{if(screenshotsAllowed())policy.reason()else "SCREENSHOTS_OFF"}},
        allowLockedRead={AudioSettings.allowLockedReads(config)},cue=LiveConnectCue(this))
    /** The user's own model server: a realtime one over TLS, or a chat server that the phone listens and speaks for. */
    private fun localDriver(request: AudioRequest): AudioDriver {
        val saved=config?.optJSONObject("live")?.optJSONObject("local")
        val model=saved?.optString("model").orEmpty()
        val address=saved?.optString("endpoint").orEmpty()
        val revision=AudioSettings.localRevision(config)
        val server=LocalEndpoint(address,model,{ localKey(address,revision) })
        if(server.isRealtime)return QwenOmniDriver(this,request,livePhone(),server.realtimeClient,MirroredScreen::jpeg,server.realtimeRequest())
        return LocalCustomDriver(this,request,livePhone(),model,server::model,{ words,failed -> ZipformerEars(ModelResources.root(this),request.language,words,failed) })
    }
    /** The key saved for the user's own server at [address], if it needs one; refused once anything has changed since [revision]. */
    private fun localKey(address: String,revision: Long): String? = try {
        EngineConfig.control(JSONObject().put("op","localCredential").put("endpoint",address).put("revision",revision)).run { if(isNull("key")) null else getString("key") }
    } catch(failure: AudioFailure) { throw failure }
    catch(_: Exception) { throw AudioFailure("CONFIG_UNAVAILABLE","Voice configuration is temporarily unavailable") }
    /** The voice and speed the user reads with in [language]. */
    private fun readingVoice(language: String): Pair<LocalVoice,Float> {
        val chosen=config?.optJSONObject("reading")?.optJSONObject(language)
        return VoiceCatalog.select(language,chosen?.optString("voiceId").orEmpty()) to (chosen?.optDouble("speed",1.0) ?: 1.0).toFloat()
    }
    private fun sharedPixels(bytes: ByteArray): SharedPixels {
        val memory=SharedMemory.create("live-screen",bytes.size)
        memory.mapReadWrite().let{view->try{view.put(bytes)}finally{SharedMemory.unmap(view)}}
        return SharedPixels(memory,memory::close)
    }
    private val dictationResolver by lazy { DictationResolver(this) }
    /** The armed wake listener (main thread writes; the wake thread reads it for notification updates). */
    @Volatile private var wake: WakeController?=null
    /** Engine sessions that have not closed yet: any of them makes the wake listener yield the microphone. */
    private val openSessions=mutableSetOf<String>()
    private var destroying=false
    private class PendingRead(val operation: EngineConfig.Control,var failure: AudioFailure?=null)
    private val pendingReads=mutableMapOf<IBinder,MutableSet<PendingRead>>()
    @Volatile private var speechSession: String?=null
    /** Written on the main thread; Live drivers read it from their workers. */
    @Volatile private var config: JSONObject? = null
    private val hostClosed = object : android.content.BroadcastReceiver() { override fun onReceive(context: android.content.Context, intent: Intent) { if(intent.action=="org.agentos.audio.STOP_PLAYBACK")runtime.revoke("canceled")else closeHostSessions() } }
    private lateinit var cli: AudioSocket
    private lateinit var configuration: EngineConfig
    private val endpoint = Messenger(Handler(Looper.getMainLooper()) { message -> receive(message); true })
    override fun onCreate() {
        super.onCreate()
        // Process start: read the exit history once (a force stop keeps wake listening off in this boot).
        // Creating the service never arms listening; only ENSURE_WAKE does.
        WakeRuntime.store(this)
        registerReceiver(hostClosed,android.content.IntentFilter("org.agentos.audio.HOST_CLOSED").apply{addAction("org.agentos.audio.STOP_PLAYBACK")},RECEIVER_NOT_EXPORTED)
        configuration = EngineConfig({ next -> main.post { updateConfiguration(next) } }, { main.post {
            config = null
            pendingReads.keys.forEach { cancelPendingReads(it,"CONFIG_UNAVAILABLE") }
            runtime.revoke("CONFIG_UNAVAILABLE")
        } })
        configuration.start()
        cli=AudioSocket(::receive)
        AudioCliHost.register(cli)
    }
    private fun updateConfiguration(snapshot: JSONObject,updatePolicy: Boolean=true) {
        val next=if(updatePolicy)snapshot else JSONObject().apply{snapshot.keys().forEach{key->put(key,snapshot.get(key))}}
        val current=config
        if(current!=null && current.optLong("audioRevision")>next.optLong("audioRevision")) {
            // Every audio-settings.json value the newer snapshot carries, so an older read never brings one back.
            for(key in listOf("audioRevision","reading","dictation","fal","live","wake"))next.put(key,current.opt(key) ?: JSONObject.NULL)
        }
        if(!updatePolicy && current!=null) {
            for(key in listOf("systemRevision","enabled","audioEnabled","apps","textTranslationConfigured"))next.put(key,current.opt(key) ?: JSONObject.NULL)
        }
        config=next
        WakeSetting.from(next)?.let { setting ->
            WakeRuntime.store(this).seen(setting.enabled,setting.allowWhenLocked,setting.voiceEnabled)
            wake?.settings(setting)
        }
        if(!next.optBoolean("enabled") || !next.optBoolean("audioEnabled"))runtime.revoke("POLICY_REVOKED")
        if(next.optJSONObject("fal")?.optBoolean("configured")!=true)runtime.revokeProfiles(AudioProfiles.fal,"PROVIDER_REMOVED")
        AudioSettings.endedLive(current,next).forEach{(profile,reason)->runtime.revokeProfiles(setOf(profile),reason)}
        for((binder,value) in clients.toMap()) {
            val uid=value.first.substringBefore(':').toInt()
            if(!allowedConfig(uid)) {
                runtime.revokeOwner(value.first,"POLICY_REVOKED")
                cancelPendingReads(binder,"POLICY_REVOKED")
            }
        }
    }

    private fun liveConfigured(snapshot: JSONObject?): Boolean = AudioSettings.liveProfile(snapshot)?.let{AudioSettings.liveConfigured(snapshot,it)}==true
    private fun cancelPendingReads(binder: IBinder,code: String) {
        pendingReads[binder]?.forEach { pending ->
            if(pending.failure==null)pending.failure=AudioFailure(code,"Audio configuration is no longer valid")
            pending.operation.close()
        }
    }
    fun closeHostSessions() { for((_, value) in clients) if(value.first.startsWith("0:") || value.first.startsWith("2000:")) runtime.disconnect(value.first) }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when(intent?.action) {
            AudioClient.ACTION_PROMOTE_LIVE -> promoteLiveForeground(intent.getStringExtra(AudioClient.EXTRA_PROMOTION))
            WakeRuntime.ACTION_ENSURE -> ensureWake()
            // The notification's buttons: the same operation as the `wakeControl` setting action.
            WakeRuntime.ACTION_PAUSE -> wakeControl("pause")
            WakeRuntime.ACTION_RESUME -> wakeControl("resume")
            WakeRuntime.ACTION_STOP -> wakeControl("stop")
        }
        // Never restarted by Android: after a process kill, listening returns with the next ENSURE_WAKE.
        return START_NOT_STICKY
    }

    /**
     * `ENSURE_WAKE` (Taku Agent's home screen resumed, or the Taku Audio page is shown): start listening
     * if the setting is on, listening is not paused or stopped, the permissions and models are there and
     * it is not already armed. Otherwise satisfy `startForegroundService` and stop at once, leaving no
     * notification behind.
     */
    private fun ensureWake() {
        if(wake!=null) { satisfyForegroundStart(); return }
        val store=WakeRuntime.store(this)
        val setting=WakeSetting.from(config) ?: WakeSetting(store.enabled,store.allowWhenLocked,store.voiceEnabled)
        if(!WakePolicy.arm(WakeRuntime.initialConditions(this,setting,store))) { satisfyForegroundStart(); return }
        val controller=WakeController(this,wakeHost)
        wake=controller;WakeRuntime.controller=controller
        if(foreground==null && !showWakeForeground(WakeStatus(WakeStatus.LISTENING,null))) {
            // Android refused a microphone foreground service (started without a visible app): nothing listens.
            wake=null;WakeRuntime.controller=null
            controller.disarm()
            satisfyForegroundStart()
            return
        }
        // Fields first; arm() reads the platform's yields and makes the first decision (nothing listens before it).
        controller.settings(setting)
        controller.sessionsChanged(openSessions.isNotEmpty())
        controller.arm()
    }

    private fun wakeControl(mode: String) {
        WakeRuntime.control(this,mode)
        // A button of a notification whose service has gone meanwhile: nothing else keeps this start.
        if(wake==null && foreground==null && speechSession==null && promotions.isEmpty)stopSelf()
    }

    /** `startForegroundService` obliges one `startForeground`; when nothing else is in the foreground it is ended at once. */
    private fun satisfyForegroundStart() {
        synchronized(foregroundLock) {
            if(foreground!=null || wake!=null)return
            val notifications=getSystemService(android.app.NotificationManager::class.java)
            notifications.createNotificationChannel(android.app.NotificationChannel(WAKE_CHANNEL,text("audio_wake_channel"),android.app.NotificationManager.IMPORTANCE_LOW))
            // No actions and no media type: Android defers showing it, and it is removed before that.
            val notification=android.app.Notification.Builder(this,WAKE_CHANNEL).setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle(text("audio_wake_title")).build()
            if(runCatching { startForeground(100,notification,android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) }.isFailure)
                runCatching { startForeground(100,notification,android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK) }
            stopForeground(STOP_FOREGROUND_REMOVE)
        }
        if(speechSession==null && promotions.isEmpty)stopSelf()
    }

    /** Shows the listening notification as this service's foreground. Returns false when Android refused it. */
    private fun showWakeForeground(status: WakeStatus): Boolean = synchronized(foregroundLock) {
        runCatching { startForeground(100,wakeNotification(status),WAKE_TYPES) }
            .onFailure { android.util.Log.w("AudioWake","foreground refused ${it.javaClass.simpleName}") }.isSuccess
    }

    private val wakeHost=object : WakeController.Host {
        override fun wakeStatus(status: WakeStatus) {
            synchronized(foregroundLock) {
                if(foreground!=null || wake==null || destroying)return
                runCatching { getSystemService(android.app.NotificationManager::class.java).notify(100,wakeNotification(status)) }
            }
        }
        override fun wakeEnded() { main.post { disarmWake() } }
    }

    /** Ends listening; the service leaves the foreground unless a session or promotion still needs it. */
    private fun disarmWake() {
        val controller=wake ?: return
        wake=null;WakeRuntime.controller=null
        controller.disarm()
        if(foreground==null && speechSession==null && promotions.isEmpty && !destroying)endForeground()
    }

    private fun text(name: String): String = getString(resources.getIdentifier(name,"string",packageName))

    private fun wakeLabel(status: WakeStatus): String =
        text(if(status.state==WakeStatus.BLOCKED)"audio_wake_blocked_${status.blockedReason ?: "unsupported"}" else "audio_wake_state_${status.state}")

    /** Public on the lock screen: state only. Every PendingIntent is explicit and immutable, to this app's own components. */
    private fun wakeNotification(status: WakeStatus): android.app.Notification {
        val notifications=getSystemService(android.app.NotificationManager::class.java)
        notifications.createNotificationChannel(android.app.NotificationChannel(WAKE_CHANNEL,text("audio_wake_channel"),android.app.NotificationManager.IMPORTANCE_LOW))
        fun service(action: String,code: Int)=android.app.PendingIntent.getService(this,code,
            Intent(this,AudioEngineService::class.java).setAction(action),android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)
        val open=android.app.PendingIntent.getActivity(this,4,Intent(this,AudioHomeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)
        val paused=status.state==WakeStatus.PAUSED
        return android.app.Notification.Builder(this,WAKE_CHANNEL).setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(text("audio_wake_title")).setContentText(wakeLabel(status))
            .setOngoing(true).setOnlyAlertOnce(true).setVisibility(android.app.Notification.VISIBILITY_PUBLIC).setContentIntent(open)
            .addAction(android.app.Notification.Action.Builder(null,text(if(paused)"audio_wake_resume" else "audio_wake_pause"),
                service(if(paused)WakeRuntime.ACTION_RESUME else WakeRuntime.ACTION_PAUSE,2)).build())
            .addAction(android.app.Notification.Action.Builder(null,text("audio_wake_stop"),service(WakeRuntime.ACTION_STOP,3)).build())
            .build()
    }
    override fun onBind(intent: Intent): IBinder = endpoint.binder
    private fun trusted(uid: Int): Boolean = uid == 0 || uid == 2000 || uid == 1000 || packageManager.checkSignatures(uid,applicationInfo.uid) == PackageManager.SIGNATURE_MATCH
    private fun allowedConfig(uid: Int,snapshot: JSONObject?=config): Boolean {
        val c = snapshot ?: return false
        return c.optBoolean("enabled") && c.optBoolean("audioEnabled") && authorizedConsumer(uid,c)
    }
    private fun authorizedConsumer(uid: Int,snapshot: JSONObject?=config): Boolean {
        val c=snapshot ?: return false
        if (uid == 0 || uid == 1000 || uid == 2000 || uid == applicationInfo.uid) return true
        val apps = c.optJSONObject("apps") ?: return false
        return packageManager.getPackagesForUid(uid)?.any { apps.optBoolean(it) } == true
    }
    private fun receive(message: Message) = receiveWithSnapshot(message,null)
    /** [refreshMs] is how long the synchronous settings read took, when one was needed. */
    private fun receiveWithSnapshot(message: Message,refreshed: JSONObject?,refreshMs: Long?=null) {
        val reply = message.replyTo ?: return
        val requestId = message.data.getString("id","")
        try {
            val uid = message.sendingUid
            if (!trusted(uid)) throw AudioFailure("PERMISSION_DENIED","Audio caller is not authorized")
            val binder = reply.binder
            if (message.what == 2) { disconnect(binder); return }
            if (message.what != 1) throw AudioFailure("INVALID_REQUEST","Unknown audio operation")
            if(clients[binder]?.first?.substringBefore(':')?.toInt()?.let { it != uid } == true) throw AudioFailure("PERMISSION_DENIED","Caller identity changed")
            val owner = clients[binder]?.first ?: run {
                val name = "$uid:${UUID.randomUUID()}"
                val death = IBinder.DeathRecipient { main.post { disconnect(binder) } }
                binder.linkToDeath(death,0); clients[binder] = name to death; name
            }
            val raw = message.data.getString("params","{}")
            if (raw.length > 32000) throw AudioFailure("INVALID_PARAMS","Audio parameters are too long")
            val params = JSONObject(raw)
            val method = message.data.getString("method","")
            val snapshot=refreshed ?: config
            AudioParameters.validate(method,params,snapshot?.optJSONObject("fal")?.optString("model"))
            if(method=="audio.session.open") {
                val previous=runtime.findRequest(owner,params.optString("requestKey"))
                if(previous!=null) {
                    val scope=params.opt("settingsScope") as? String
                    if(runtime.dictationMetadata(owner,previous)?.settingsScope!=scope)throw AudioFailure("REQUEST_CONFLICT","Repeated request has different content")
                    if(scope!=null) {
                        respond(reply,requestId,sessionInfo(owner,previous).put("generation",previous).put("phase",runtime.status(owner,previous).phase.name))
                        return
                    }
                }
            }
            // Live Talk trusts the subscribed configuration only when it already allows this caller and the
            // provider is configured; a cached "not configured" or "disabled" is re-read so a key saved
            // milliseconds ago is never refused from a stale snapshot.
            val liveRequest=params.optString("purpose")=="LIVE_TALK" && (method=="audio.session.open" || method=="audio.capabilities" && !params.has("settingsScope"))
            val liveCacheHit=refreshed==null && liveRequest && config.let{ it!=null && allowedConfig(uid,it) && liveConfigured(it) }
            if(refreshed==null && !liveCacheHit && (method=="audio.session.open" && params.optString("purpose","DICTATION") in setOf("DICTATION","LIVE_TALK") || method=="audio.capabilities" && (params.has("settingsScope") || params.optString("purpose")=="LIVE_TALK"))) {
                refresh(message,owner)
                return
            }
            val result = when(method) {
                "audio.capabilities" -> capabilities(uid,owner,params,snapshot)
                "audio.session.open", "audio.legacy.acquire" -> {
                    if ((uid == 0 || uid == 2000) && !AudioHostActivity.visible) throw AudioFailure("HOST_REQUIRED","Open the audio window on the device first")
                    if (!allowedConfig(uid,snapshot) || !allowedConfig(uid)) throw AudioFailure("POLICY_DISABLED","Audio features are paused or the configuration service is unavailable")
                    val legacy = method == "audio.legacy.acquire"
                    if (legacy && uid != 1000) throw AudioFailure("PERMISSION_DENIED","For existing native audio entry points only")
                    val mode=getSystemService(android.media.AudioManager::class.java).mode
                    if(params.optString("purpose")!="CALL_TRANSLATE" && runtime.findRequest(owner,params.optString("requestKey"))==null && (mode==android.media.AudioManager.MODE_IN_CALL || mode==android.media.AudioManager.MODE_IN_COMMUNICATION))throw AudioFailure("RESOURCE_BUSY","A call is using audio resources")
                    val purpose=if(legacy) "LEGACY_REALTIME" else params.optString("purpose","DICTATION")
                    val language=params.optString("language","zh-CN")
                    val call=purpose=="CALL_TRANSLATE"
                    val media=purpose in listOf("MEDIA_TRANSLATE","CALL_TRANSLATE")
                    val targetLanguage=params.optString("targetLanguage","zh-CN")
                    val liveProfile = if (purpose == "LIVE_TALK") {
                        val previous = runtime.findRequest(owner, params.optString("requestKey"))
                        val profile = previous?.let { runtime.request(owner, it).profileId } ?: AudioSettings.liveProfile(snapshot)?.id
                            ?: throw AudioFailure("UNSUPPORTED_PROFILE", "Choose a Live Talk provider again in Taku Audio")
                        if (params.has("profileId") && params.getString("profileId") != profile)
                            throw AudioFailure(if (previous == null) "UNSUPPORTED_PROFILE" else "REQUEST_CONFLICT", "Live Talk uses the selected provider")
                        profile
                    } else null
                    val selectedProfile=liveProfile ?: params.optString("profileId",if(legacy)"native-realtime" else if(media)AudioProfiles.defaultMedia(snapshot?.optJSONObject("fal")?.optString("model"),call) else if(purpose=="SPEAK")"kokoro" else "zipformer")
                    val hybrid=selectedProfile=="local-hybrid"
                    val defaults=snapshot?.optJSONObject("reading")?.optJSONObject(if(hybrid)targetLanguage else language)
                    val outgoingProfile=params.optString("outgoingProfileId",selectedProfile)
                    val needsFal = media && (selectedProfile in AudioProfiles.fal || call && outgoingProfile in AudioProfiles.fal)
                    if(needsFal && snapshot?.optJSONObject("fal")?.optBoolean("configured")!=true)throw AudioFailure("PROVIDER_NOT_CONFIGURED","Add a fal Key in Taku Audio first")
                    AudioProfiles.live(liveProfile)?.let{if(!AudioSettings.liveConfigured(snapshot,it))throw AudioFailure("PROVIDER_NOT_CONFIGURED",setupMessage(it))}
                    val voice=if(purpose=="SPEAK" || media)params.optString("voiceId",if(purpose=="SPEAK" || hybrid)defaults?.optString("voiceId") ?: "" else "")else ""
                    val speed=if(purpose=="SPEAK" || hybrid)params.optDouble("speed",defaults?.optDouble("speed",1.0) ?: 1.0).toFloat()else 1f
                    if(purpose=="DICTATION" || purpose=="LIVE_TALK") {
                        if(checkSelfPermission("android.permission.RECORD_AUDIO")!=PackageManager.PERMISSION_GRANTED)throw AudioFailure("PERMISSION_DENIED","Allow the audio engine to use the microphone")
                        if(runtime.resources(owner).busy && runtime.findRequest(owner,params.optString("requestKey"))==null)throw AudioFailure("RESOURCE_BUSY","Audio resources are in use")
                    }
                    val resolved=if(purpose=="DICTATION")dictationResolver.resolve(
                        if(params.has("settingsScope"))DictationSource.Scoped else DictationSource.Explicit(language,selectedProfile),
                        snapshot ?: throw AudioFailure("CONFIG_UNAVAILABLE","Audio configuration service unavailable"))else null
                    val request=resolved?.request ?: AudioRequest(purpose,language,selectedProfile,voice,speed,targetLanguage,params.optString("targetPackage",""),params.optString("output","CAPTIONS"),params.optString("originalAudio","KEEP"),outgoingProfile,
                        params.optString("outgoingVoiceId",if(outgoingProfile=="local-hybrid")snapshot?.optJSONObject("reading")?.optJSONObject(language)?.optString("voiceId") ?: "" else ""),
                        params.optDouble("outgoingSpeed",if(outgoingProfile=="local-hybrid")snapshot?.optJSONObject("reading")?.optJSONObject(language)?.optDouble("speed",1.0) ?: 1.0 else 1.0).toFloat(),params.optBoolean("interruptible",false),params.optBoolean("muted",false),
                        params.optJSONArray("history")?.let{turns->List(turns.length()){index->turns.getJSONObject(index).let{LiveHistoryTurn(it.getString("role"),it.getString("text"))}}} ?: emptyList(),params.opt("video") as? String,
                        params.opt("wake") as? String,params.optBoolean("greet",false),params.optBoolean("screenActions",false))
                    if(purpose=="SPEAK")VoiceCatalog.select(request.language,request.voiceId)
                    if(request.interruptible || purpose=="LIVE_TALK") {
                        if(checkSelfPermission("android.permission.RECORD_AUDIO")!=PackageManager.PERMISSION_GRANTED)throw AudioFailure("PERMISSION_DENIED","Allow the audio engine to use the microphone")
                        // Live Talk without AEC opens in turn-taking (LiveDuplex); interruptible reading still needs AEC.
                        if(request.interruptible && !AudioCapabilities.aecAvailable())throw AudioFailure("AEC_UNAVAILABLE","This device has no echo cancellation. Use turn-taking mode")
                    }
                    val requestKey=params.optString("requestKey")
                    val cue=LiveConnectCuePolicy.startCueOnOpen(purpose,muted=request.muted,
                        clientCued=!params.optBoolean("startCue",true),repeated=requestKey.isNotEmpty() && runtime.findRequest(owner,requestKey)!=null,
                        wake=request.wake!=null)
                    val id=openSession(owner,request,requestKey,resolved?.metadata,cue) { event -> send(reply,event.json()) }
                    // The session that opened owns the foreground now; its own promotion is claimed.
                    claimPromotion(params.opt("promotion") as? String)
                    sessionInfo(owner,id).put("generation",id).put("phase",runtime.status(owner,id).phase.name).apply {
                        if(purpose=="LIVE_TALK")put("connectTiming",JSONObject().put("configCacheHit",refreshed==null).put("configRefreshMs",refreshMs ?: JSONObject.NULL))
                    }
                }
                "audio.session.append" -> {
                    runtime.append(owner,params.getString("sessionId"),params.getLong("index"),params.getString("text"));JSONObject()
                }
                "audio.session.finish" -> {
                    val id = params.getString("sessionId"); runtime.finish(owner,id)
                    JSONObject()
                }
                "audio.session.close" -> { runtime.close(owner,params.getString("sessionId")); JSONObject() }
                "audio.live.mute" -> {runtime.live(owner,params.getString("sessionId"),LiveAudioCommand.Mute(params.getBoolean("muted")));JSONObject()}
                "audio.live.text" -> {runtime.live(owner,params.getString("sessionId"),LiveAudioCommand.Text(params.getString("text")));JSONObject()}
                "audio.live.result" -> {runtime.live(owner,params.getString("sessionId"),LiveAudioCommand.Result(params.getString("offerId"),params.getString("afterInput"),params.getString("text")));JSONObject()}
                "audio.live.tool" -> {runtime.live(owner,params.getString("sessionId"),LiveAudioCommand.ToolResult(params.getString("callId"),params.getString("result")));JSONObject()}
                "audio.live.video" -> {
                    val source=params.getString("source")
                    // Android's assistant screenshot switch also turns off Live screen sharing; turning sharing off is always allowed.
                    // Its own code, apart from a capture that failed, so Live Talk can point the user to that switch.
                    if(source=="screen" && !screenshotsAllowed())
                        throw AudioFailure("SCREENSHOTS_OFF","Assistant screenshots are turned off")
                    runtime.live(owner,params.getString("sessionId"),LiveAudioCommand.SetVideo(source));JSONObject()}
                "audio.live.keyframe" -> {runtime.live(owner,params.getString("sessionId"),LiveAudioCommand.RequestKeyframe(params.getString("reason")));JSONObject()}
                "audio.live.context" -> {runtime.live(owner,params.getString("sessionId"),LiveAudioCommand.ContextNote(params.getString("text")));JSONObject()}
                "audio.live.snapshot" -> { snapshot(reply,requestId,owner,params.getString("sessionId"));return }
                "audio.session.status" -> { val id=params.getString("sessionId");val data=runtime.status(owner,id).json().getJSONObject("data");val info=sessionInfo(owner,id);info.keys().forEach{key->data.put(key,info.get(key))}
                    // Kept apart from the latest event: a Level never hides it, and a failed connect keeps it after Closed.
                    runtime.connectTiming(owner,id)?.let{data.put("connectTiming",timingJson(it))};data }
                else -> throw AudioFailure("METHOD_NOT_FOUND","Audio method is not implemented")
            }
            respond(reply,requestId,result)
        } catch (e: Exception) {
            releaseIfOpen(message)
            respondFailure(reply,requestId,e)
        }
    }
    private fun setupMessage(profile: LiveProfile): String = when(profile.id) {
        AudioProfiles.LIVE_SKYDIVE -> "Sign in to ChatGPT in Settings first"
        AudioProfiles.LIVE_LOCAL -> "Add the address of your model server in Taku Audio first"
        AudioProfiles.LIVE_QWEN -> "Add a Qwen API key in Taku Audio first"
        AudioProfiles.LIVE_MOSS -> "Add a MOSS API key in Taku Audio first"
        AudioProfiles.LIVE_GEMINI -> "Add a Gemini Live key in Taku Audio first"
        else -> "Add a fal Key in Taku Audio first"
    }
    /** Opens a session and takes the foreground and microphone accounting it needs. */
    private fun openSession(owner: String,request: AudioRequest,requestKey: String,metadata: DictationSessionMetadata?,
        startCue: Boolean=false,deliver: (AudioEvent)->Unit): String {
        val purpose=request.purpose
        val call=purpose=="CALL_TRANSLATE"
        val media=purpose in listOf("MEDIA_TRANSLATE","CALL_TRANSLATE")
        // For a client that did not cue its own entry.
        if(startCue)StartCue.play(this,"request")
        if(purpose=="SPEAK" || media || purpose=="LIVE_TALK")showPlaybackNotification(if(purpose=="LIVE_TALK")"Taku Live Talk" else if(call)"Taku is translating this call in both directions" else if(media)"Taku is translating video audio" else if(request.interruptible)"Taku is reading and listening for interruptions"else "Taku is reading",call || request.interruptible || purpose=="LIVE_TALK")
        val id=try {runtime.open(owner,request,{ event -> main.post {
            deliver(event)
            if(event.type=="Closed" && openSessions.remove(event.sessionId))wake?.sessionsChanged(openSessions.isNotEmpty())
            // Another client's pending promotion keeps the foreground until it is claimed, refused or times out.
            if(event.type=="Closed" && speechSession==event.sessionId){speechSession=null;if(promotions.isEmpty)endForeground()}
            else if(speechSession==event.sessionId)event.live?.let(::liveNotification)
        } },requestKey,metadata)}catch(e: Exception){if(speechSession==null && promotions.isEmpty)endForeground();throw e}
        if((purpose=="SPEAK" || media || purpose=="LIVE_TALK") && runtime.status(owner,id).phase!=AudioPhase.Closed)speechSession=id
        // Any engine session (Live, dictation, reading, translation) takes the microphone from wake listening.
        // A Live call that claimed the wake capture keeps that recorder until its own microphone starts.
        if(runtime.status(owner,id).phase!=AudioPhase.Closed && openSessions.add(id))wake?.sessionsChanged(true)
        return id
    }

    private fun refresh(message: Message,owner: String) {
        val reply=message.replyTo
        val binder=reply.binder
        val requestId=message.data.getString("id","")
        val retained=Message.obtain(message)
        val operation=EngineConfig.Control(JSONObject().put("op","read"))
        val pending=PendingRead(operation)
        pendingReads.getOrPut(binder){mutableSetOf()}.add(pending)
        val began=SystemClock.elapsedRealtime()
        Thread({
            val result=runCatching{operation.use{it.execute()}}
            val elapsed=SystemClock.elapsedRealtime()-began
            main.post {
                pendingReads[binder]?.let { reads -> reads.remove(pending);if(reads.isEmpty())pendingReads.remove(binder) }
                try {
                    if(clients[binder]?.first==owner) {
                        val invalid=pending.failure ?: if(config==null)AudioFailure("CONFIG_UNAVAILABLE","Audio configuration service unavailable")else null
                        if(invalid!=null){releaseIfOpen(retained);respondFailure(reply,requestId,invalid)}
                        else result.fold({ snapshot ->
                        updateConfiguration(snapshot,updatePolicy=false)
                        receiveWithSnapshot(retained,config,elapsed)
                    },{releaseIfOpen(retained);respondFailure(reply,requestId,it as? AudioFailure ?: AudioFailure("CONFIG_UNAVAILABLE","Audio configuration service unavailable"))})
                    } else releaseIfOpen(retained)
                }finally{retained.recycle()}
            }
        },"audio-settings-read").start()
    }
    /**
     * One PNG of the screen the caller's MOSS-Live session is sharing, for a delegated task. The reply
     * carries a read-only pipe in `file`; pixels never travel as JSON. Refused unless that session is
     * sharing an unmasked screen, the device is unlocked and assistant screenshots are allowed.
     */
    /** Android's assistant screenshots switch (default on); off, Live never shares or snapshots the screen. */
    private fun screenshotsAllowed()=android.provider.Settings.Secure.getInt(contentResolver,"assist_screenshot_enabled",1)!=0

    private fun snapshot(reply: Messenger,requestId: String,owner: String,id: String) {
        val request=runtime.request(owner,id)
        if(request.purpose!="LIVE_TALK" || AudioProfiles.live(request.profileId)?.capabilities?.contains(LiveCapability.SNAPSHOT)!=true || runtime.status(owner,id).phase!=AudioPhase.Running)
            throw AudioFailure("SESSION_CHANGED","Live Talk is not running")
        if(!MossLiveDriver.screenShared)throw AudioFailure("SCREENSHOT_UNAVAILABLE","Share the screen in Live Talk first")
        if(getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked || !getSystemService(PowerManager::class.java).isInteractive)
            throw AudioFailure("DEVICE_LOCKED","Unlock the device first")
        if(!screenshotsAllowed())
            throw AudioFailure("SCREENSHOT_UNAVAILABLE","Assistant screenshots are turned off")
        Thread({
            try {
                val file=LiveVideoIo.snapshot(this)
                main.post {
                    try {
                        reply.send(Message.obtain(null,1).apply { data=Bundle().apply {
                            putString("json",JSONObject().put("protocol","taku/0.1").put("type","response").put("id",requestId).put("ok",true)
                                .put("result",JSONObject().put("format","png")).toString())
                            putParcelable("file",file)
                        } })
                    } catch(_: RemoteException) { } finally { runCatching { file.close() } }
                }
            } catch(e: Exception) { main.post { respondFailure(reply,requestId,e) } }
        },"audio-live-snapshot").start()
    }
    private fun respond(reply: Messenger,id: String,result: JSONObject) {
        send(reply,JSONObject().put("protocol","taku/0.1").put("type","response").put("id",id).put("ok",true).put("result",result))
    }
    private fun respondFailure(reply: Messenger,id: String,error: Throwable) {
        send(reply,JSONObject().put("protocol","taku/0.1").put("type","response").put("id",id).put("ok",false)
            .put("error",JSONObject().put("code",(error as? AudioFailure)?.code ?: "INVALID_REQUEST").put("message",(error as? AudioFailure)?.message ?: "Audio request did not complete").put("retryable",false)))
    }
    private fun sessionInfo(owner: String,id: String): JSONObject {
        val request=runtime.request(owner,id)
        return JSONObject().put("sessionId",id).put("purpose",request.purpose).put("language",request.language)
            .put("profileId",request.profileId).put("processing",if(request.purpose=="LIVE_TALK")AudioProfiles.live(request.profileId)?.processing else if(request.purpose=="LEGACY_REALTIME")"EXTERNAL_LEGACY" else if(request.purpose=="CALL_TRANSLATE")if(request.profileId in AudioProfiles.fal || request.outgoingProfileId in AudioProfiles.fal)"CLOUD_AUDIO" else "CLOUD_TEXT" else if(request.profileId=="local-hybrid")"CLOUD_TEXT" else if(request.purpose in listOf("MEDIA_TRANSLATE","CALL_TRANSLATE"))"CLOUD_AUDIO" else "LOCAL_ONLY")
            .put("voiceId",if(request.purpose=="SPEAK")VoiceCatalog.select(request.language,request.voiceId).id else if(request.profileId=="fal-grok")request.voiceId.ifBlank{"eve"} else if(request.profileId=="local-hybrid")VoiceCatalog.select(request.targetLanguage,request.voiceId).id else "").put("speed",request.speed).put("interruptible",request.interruptible)
            .put("outgoingProfileId",request.outgoingProfileId).put("outgoingProcessing",if(request.outgoingProfileId=="local-hybrid")"CLOUD_TEXT" else "CLOUD_AUDIO").put("outgoingVoiceId",if(request.outgoingProfileId=="fal-grok")request.outgoingVoiceId.ifBlank{"eve"}else if(request.outgoingProfileId=="local-hybrid")VoiceCatalog.select(request.language,request.outgoingVoiceId).id else "").put("outgoingSpeed",request.outgoingSpeed)
            .put("targetLanguage",request.targetLanguage).put("targetPackage",request.targetPackage).put("output",request.output).put("originalAudio",request.originalAudio)
            .putDictation(runtime.dictationMetadata(owner,id),request.profileId,request.language,runtime.drainDeadlineMonotonicMs(owner,id))
    }
    /** A refused `audio.session.open` releases only the promotion that same client named in its `promotion` parameter. */
    private fun releaseIfOpen(message: Message) {
        if(message.data.getString("method","")!="audio.session.open")return
        releasePromotion(runCatching{JSONObject(message.data.getString("params","{}")).opt("promotion") as? String}.getOrNull())
    }
    private val promotions=LivePromotions({ task,delay -> main.postDelayed(task,delay) },main::removeCallbacks,{ "anonymous-${UUID.randomUUID()}" })
    /**
     * Releases promotion [token] (open refused before a session existed, or its timeout ran out). The foreground
     * ends only when no session runs and no other client's promotion is still pending, so no listening
     * notification or started service outlives the promotions, and one client's failure never ends another's.
     */
    private fun releasePromotion(token: String?) {
        if(promotions.release(token) && speechSession==null && promotions.isEmpty && synchronized(foregroundLock){foreground!=null})endForeground()
    }
    private fun claimPromotion(token: String?) {
        if(speechSession!=null)promotions.claim(token)
    }
    private fun promoteLiveForeground(token: String?) {
        val notifications=getSystemService(android.app.NotificationManager::class.java)
        notifications.createNotificationChannel(android.app.NotificationChannel("audio-reading","Read aloud",android.app.NotificationManager.IMPORTANCE_LOW))
        synchronized(foregroundLock) {
            val active=foreground ?: foregroundNotification("Taku Live Talk",LIVE_LISTENING,true).also {
                foreground=it;foregroundTitle="Taku Live Talk";liveVideoText=null
            }
            foregroundMicrophone=true
            if(runCatching { startForeground(100,active,foregroundTypes()) }.isFailure) {
                foregroundMicrophone=false
                runCatching { startForeground(100,active,foregroundTypes()) }
            }
        }
        // A promotion without a token (an older client) is still released by its timeout.
        if(speechSession==null)promotions.promoted(token,PROMOTION_GRACE_MS,::releasePromotion)
    }
    private fun showPlaybackNotification(title: String,microphone: Boolean=false) {
        val notifications=getSystemService(android.app.NotificationManager::class.java)
        notifications.createNotificationChannel(android.app.NotificationChannel("audio-reading","Read aloud",android.app.NotificationManager.IMPORTANCE_LOW))
        val live=title=="Taku Live Talk"
        val notification=foregroundNotification(title,if(live)LIVE_LISTENING else "Tap to stop",live)
        synchronized(foregroundLock) {
            foreground=notification;foregroundTitle=title;foregroundMicrophone=microphone;foregroundProjection=false
            liveVideoText=null
            startForeground(100,notification,foregroundTypes())
        }
    }
    private fun foregroundNotification(title: String,text: String,live: Boolean): android.app.Notification {
        val stop=android.app.PendingIntent.getBroadcast(this,1,Intent("org.agentos.audio.STOP_PLAYBACK").setPackage(packageName),android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)
        // Live Talk keeps running on the lock screen; its notification shows only non-private status there.
        return android.app.Notification.Builder(this,"audio-reading").setSmallIcon(android.R.drawable.ic_lock_silent_mode_off)
            .setContentTitle(title).setContentText(text).setOngoing(true).setOnlyAlertOnce(true)
            .setVisibility(if(live)android.app.Notification.VISIBILITY_PUBLIC else android.app.Notification.VISIBILITY_PRIVATE)
            .addAction(android.app.Notification.Action.Builder(null,"Stop",stop).build()).build()
    }
    /** Guards the foreground notification and its types; the video thread and the main thread both change them. */
    private val foregroundLock=Any()
    private var foreground: android.app.Notification?=null
    private var foregroundTitle=""
    private var foregroundMicrophone=false
    private var foregroundProjection=false
    private var liveVideoText: String?=null
    /**
     * While wake listening is armed the microphone type stays, also during a reading or translation that
     * needs none: dropping it would make [endForeground] add it back, often from the background, where
     * Android refuses it and listening would stop.
     */
    private fun foregroundTypes()=android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or
        (if(foregroundMicrophone || wake!=null)android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0) or
        (if(foregroundProjection)android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0)
    /**
     * Leaves the foreground; afterwards no late video callback can bring the notification back. While
     * wake listening is armed the listening notification takes its place instead and the service stays.
     */
    private fun endForeground() {
        synchronized(foregroundLock) {
            foreground=null;foregroundProjection=false;liveVideoText=null
            val controller=wake
            if(controller!=null && !destroying) {
                if(showWakeForeground(controller.status))return
                wake=null;WakeRuntime.controller=null;controller.disarm()
            }
            stopForeground(STOP_FOREGROUND_REMOVE)
        }
        stopSelf()
    }
    /**
     * Adds the media-projection foreground type only while screen capture runs and drops it as soon
     * as it stops. Once the session's foreground has ended this never starts it again: a
     * request to add a type fails, and a request to drop one is a no-op.
     */
    override fun videoForeground(projection: Boolean) {
        synchronized(foregroundLock) {
            if(foreground==null || speechSession==null) {
                if(projection)throw AudioFailure("SESSION_CHANGED","Live Talk has ended")
                return
            }
            foregroundProjection=projection
            try { startForeground(100,foreground!!,foregroundTypes()) }
            catch(e: Exception) {
                foregroundProjection=false
                runCatching { startForeground(100,foreground!!,foregroundTypes()) }
                if(projection)throw AudioFailure("PERMISSION_DENIED","Video capture is not allowed right now")
            }
        }
    }
    /** Keeps the lock-screen notification true to what Live Talk is doing, without private content. */
    private fun liveNotification(event: LiveAudioEvent) {
        synchronized(foregroundLock) {
            if(foreground==null || foregroundTitle!="Taku Live Talk")return
            if(event !is LiveAudioEvent.Video)return
            liveVideoText=if(!event.active)null else "Sharing your screen"
            val notification=foregroundNotification(foregroundTitle,listOfNotNull(liveVideoText,LIVE_LISTENING).joinToString(" · "),true)
            foreground=notification
            runCatching { getSystemService(android.app.NotificationManager::class.java).notify(100,notification) }
        }
    }
    private fun capabilities(uid: Int,owner: String,filter: JSONObject,snapshot: JSONObject?=config): JSONObject {
        val dictationView=dictationResolver.inspect(snapshot ?: JSONObject())
        val scoped=filter.has("settingsScope")
        val selectedPurpose=filter.optString("purpose",if(scoped)"DICTATION"else "")
        val scopedLanguage=dictationView.toJson().optString("resolvedLanguage","")
        val dictationBackends=mutableMapOf<String,List<DictationBackendStatus>>()
        val models = ModelResources.root(this)
        val languages = org.json.JSONArray()
        val installedLanguages=mutableSetOf<String>()
        for ((language,path) in listOf("zh-CN" to "asr-zh","en-US" to "asr")) {
            if(ModelResources.ready(models,language)){languages.put(language);installedLanguages.add(language)}
        }
        val voices=org.json.JSONArray()
        val ttsReady=ModelResources.ttsReady(models)
        for(voice in VoiceCatalog.voices)voices.put(JSONObject().put("id",voice.id).put("language",voice.language).put("label",voice.label))
        val fal=snapshot?.optJSONObject("fal")?.optBoolean("configured")==true
        val routing=checkSelfPermission("android.permission.MODIFY_AUDIO_ROUTING")==PackageManager.PERMISSION_GRANTED
        val mediaProfiles=org.json.JSONArray()
        for(profile in AudioProfiles.media) {
            val hybrid=profile=="local-hybrid"
            mediaProfiles.put(JSONObject().put("id",profile).put("processing",if(hybrid)"CLOUD_TEXT" else "CLOUD_AUDIO").put("experimental",true)
                .put("languages",org.json.JSONArray(if(hybrid)listOf("en-US","zh-CN")else listOf("en-US","zh-CN","ja-JP","ko-KR")))
                .put("purposes",org.json.JSONArray(if(profile=="fal-whisper")listOf("MEDIA_TRANSLATE")else listOf("MEDIA_TRANSLATE","CALL_TRANSLATE")))
                .put("outputs",org.json.JSONArray(if(profile=="fal-whisper")listOf("CAPTIONS")else listOf("CAPTIONS","SPEECH")))
                .put("requiresTextModel",hybrid || profile=="fal-whisper")
                .put("configured",if(hybrid)snapshot!=null else fal).put("routingGranted",routing).put("sourceTranscript",profile!="fal-kotoba")
                .put("asrResourcesReady",if(hybrid)languages.length()==2 else true).put("ttsResourcesReady",if(hybrid)ttsReady else true)
                .put("voices",org.json.JSONArray(if(hybrid)VoiceCatalog.voices.map{it.id}else if(profile=="fal-grok")AudioProfiles.grokVoices.keys.toList() else emptyList<String>())))
        }
        val resource=runtime.resources(owner)
        val permissions=JSONObject()
        for(name in listOf("RECORD_AUDIO","CAPTURE_AUDIO_OUTPUT","CAPTURE_VIDEO_OUTPUT","MODIFY_AUDIO_ROUTING","CALL_AUDIO_INTERCEPTION","POST_NOTIFICATIONS"))permissions.put(name,checkSelfPermission("android.permission.$name")==PackageManager.PERMISSION_GRANTED)
        val mode=getSystemService(android.media.AudioManager::class.java).mode
        val inCall=mode==android.media.AudioManager.MODE_IN_CALL || mode==android.media.AudioManager.MODE_IN_COMMUNICATION
        val common=mutableListOf<String>()
        if(snapshot==null)common.add("CONFIG_UNAVAILABLE")
        else {
            if(!snapshot.optBoolean("enabled") || !snapshot.optBoolean("audioEnabled"))common.add("POLICY_DISABLED")
            if(!authorizedConsumer(uid,snapshot))common.add("CONSUMER_NOT_AUTHORIZED")
        }
        if(resource.busy)common.add("RESOURCE_BUSY")
        if((uid==0 || uid==2000) && !AudioHostActivity.visible)common.add("HOST_REQUIRED")
        val availability=org.json.JSONArray()
        for(purpose in listOf("DICTATION","SPEAK","MEDIA_TRANSLATE","CALL_TRANSLATE","LIVE_TALK")) {
            if(selectedPurpose.isNotEmpty() && selectedPurpose!=purpose)continue
            val media=purpose in listOf("MEDIA_TRANSLATE","CALL_TRANSLATE")
            // An empty profile stands for a saved choice this build does not know: listed as unavailable, never replaced.
            val live=if(purpose=="LIVE_TALK")AudioSettings.liveProfile(snapshot)else null
            val profiles=if(purpose=="LIVE_TALK")listOf(live?.id ?: "") else if(media)AudioProfiles.media else if(purpose=="DICTATION")AudioProfiles.dictation.keys else listOf("kokoro")
            for(profile in profiles) {
                if(purpose=="CALL_TRANSLATE" && profile=="fal-whisper")continue
                val supported=if(purpose=="DICTATION")AudioProfiles.dictation.getValue(profile).languages else if(media && profile!="local-hybrid")listOf("en-US","zh-CN","ja-JP","ko-KR")else listOf("en-US","zh-CN")
                val inputs=if(scoped && purpose=="DICTATION")listOf(scopedLanguage)else if(filter.has("language"))listOf(filter.getString("language"))else supported
                val outputs=if(!media)listOf("")else if(purpose=="CALL_TRANSLATE")listOf("SPEECH")else if(profile=="fal-whisper")listOf("CAPTIONS")else listOf("CAPTIONS","SPEECH")
                for(language in inputs)for(output in outputs) {
                    val reasons=common.toMutableList();val required=mutableListOf<String>()
                    val dictationStatus=if(purpose=="DICTATION") {
                        val statuses=if(scoped)dictationView.backends else dictationBackends.getOrPut(language){dictationResolver.inspect(language,snapshot ?: JSONObject())}
                        statuses.first{it.profileId==profile}
                    }else null
                    if(dictationStatus!=null)reasons.addAll(dictationStatus.unavailableReasons)
                    else if(language !in supported)reasons.add("UNSUPPORTED_LANGUAGE")
                    if(purpose=="DICTATION" || purpose=="CALL_TRANSLATE" || purpose=="LIVE_TALK")required.add("RECORD_AUDIO")
                    if(media){required.add("CAPTURE_AUDIO_OUTPUT");required.add("MODIFY_AUDIO_ROUTING")}
                    if(purpose=="CALL_TRANSLATE")required.add("CALL_AUDIO_INTERCEPTION")
                    val missing=required.filter{!permissions.optBoolean(it)}
                    if(missing.isNotEmpty())reasons.add("PERMISSION_DENIED")
                    if(inCall && purpose!="CALL_TRANSLATE")reasons.add("CALL_IN_PROGRESS")
                    if(!inCall && purpose=="CALL_TRANSLATE")reasons.add("CALL_UNAVAILABLE")
                    val needsAsr=profile=="local-hybrid" || live?.hearsOnPhone==true
                    val needsTts=purpose=="SPEAK" || profile=="local-hybrid" && output=="SPEECH" || live?.speaksOnPhone==true
                    if(purpose=="LIVE_TALK" && live==null && snapshot!=null)reasons.add("UNSUPPORTED_PROFILE")
                    val modelReady=if(dictationStatus!=null)"MODEL_MISSING" !in dictationStatus.unavailableReasons else (!needsAsr || language in installedLanguages) && (!needsTts || ttsReady)
                    if(dictationStatus==null && language in supported && !modelReady)reasons.add("MODEL_MISSING")
                    val textConfigured=snapshot?.optBoolean("textTranslationConfigured")==true
                    val configured=when {
                        purpose=="LIVE_TALK" -> liveConfigured(snapshot)
                        profile in AudioProfiles.fal -> fal
                        profile=="local-hybrid" -> textConfigured
                        else -> true
                    }
                    if(dictationStatus==null && !configured && (live!=null || profile in AudioProfiles.fal))reasons.add("PROVIDER_NOT_CONFIGURED")
                    if(media && profile in listOf("local-hybrid","fal-whisper") && !textConfigured)reasons.add("TEXT_MODEL_NOT_CONFIGURED")
                    val row=JSONObject().put("purpose",purpose).put("profileId",profile).put("language",language).put("output",output)
                        .put("registered",purpose!="LIVE_TALK" || live!=null).put("configured",configured).put("modelResourcesReady",modelReady)
                        .put("available",reasons.isEmpty()).put("unavailableReasons",org.json.JSONArray(reasons)).put("missingPermissions",org.json.JSONArray(missing))
                        .put("requiredPermissions",org.json.JSONArray(required)).put("sourceChecked",false).put("requiresActiveSource",media)
                    if(purpose=="LIVE_TALK")row.put("duplex",AudioCapabilities.liveTalkDuplex()).put("degradedReasons",org.json.JSONArray(if(AudioCapabilities.aecAvailable())emptyList() else listOf(LiveDuplex.AEC_UNAVAILABLE)))
                    if(dictationStatus!=null)row.put("processing",dictationStatus.processing).put("maxCaptureMs",dictationStatus.maxCaptureMs ?: JSONObject.NULL).put("drainTimeoutMs",dictationStatus.drainTimeoutMs)
                    availability.put(row)
                }
            }
        }
        val interruption=JSONObject().put("registered",true).put("experimental",true).put("echoCancelerAvailable",AudioCapabilities.aecAvailable())
            .put("requiresMicrophone",true).put("readyRecognitionLanguages",languages).put("qualityVerified",false)
        return JSONObject().put("speechInterruption",interruption).put("availability",availability).put("permissions",permissions).put("consumerAuthorized",authorizedConsumer(uid,snapshot))
            .put("dictation",JSONObject().put("assistant-entry",dictationView.toJson()))
            .put("live",JSONObject().put("configured",liveConfigured(snapshot)).put("profileId",AudioSettings.liveProfile(snapshot)?.id ?: "").put("echoCancelerAvailable",AudioCapabilities.aecAvailable()).put("duplex",AudioCapabilities.liveTalkDuplex()).put("qualityVerified",false)
                .put("video",JSONObject().put("providers",org.json.JSONArray(AudioProfiles.liveProfiles.filter{LiveCapability.SCREEN_SHARE in it.capabilities}.map{it.id}))
                    .put("screen",if(checkSelfPermission(LiveVideoIo.CAPTURE_VIDEO_OUTPUT)==PackageManager.PERMISSION_GRANTED)"system" else "consent"))
                .put("profiles",org.json.JSONArray().apply{for(profile in AudioProfiles.liveProfiles)put(profile.toJson().put("configured",AudioSettings.liveConfigured(snapshot,profile)))}))
            .put("resourceState",JSONObject().put("busy",resource.busy).put("purpose",resource.purpose).put("profileId",resource.profileId).put("phase",resource.phase?.name ?: "Idle")
                .put("ownedByCaller",resource.ownedByCaller).put("previousRestoreConfirmed",resource.previousRestoreConfirmed ?: JSONObject.NULL))
            .put("availabilityScope","Local prerequisites only; source, remote authorization and connectivity are checked at open")
            .put("purposes",org.json.JSONArray().put("DICTATION").put("SPEAK").put("MEDIA_TRANSLATE").put("CALL_TRANSLATE").put("LIVE_TALK"))
            .put("ttsResourcesReady",ttsReady).put("voices",voices).put("readingDefaults",snapshot?.optJSONObject("reading") ?: JSONObject()).put("systemRevision",snapshot?.optLong("systemRevision") ?: 0).put("audioRevision",snapshot?.optLong("audioRevision") ?: 0)
            .put("languages",languages).put("profileId","zipformer").put("processing","LOCAL_ONLY")
            .put("configured",snapshot != null).put("enabled",snapshot?.optBoolean("enabled") == true && snapshot?.optBoolean("audioEnabled") == true)
            .put("resourcesReady",languages.length()>0).put("falConfigured",fal).put("mediaRoutingGranted",routing)
            .put("falRealtimeAvailable",fal && routing).put("mediaProfiles",mediaProfiles)
            .put("callRouting",JSONObject(PlatformCallCapture.capabilities(this))).put("callExperimental",true)
            .put("defaultMediaProfile","fal-${snapshot?.optJSONObject("fal")?.optString("model","kotoba") ?: "kotoba"}")
    }
    private fun send(reply: Messenger, json: JSONObject) { try {
        reply.send(Message.obtain(null,1).apply { data = Bundle().apply { putString("json",json.toString()) } })
    } catch (_: RemoteException) { main.post { disconnect(reply.binder) } } }
    private fun disconnect(binder: IBinder) {
        pendingReads.remove(binder)?.forEach{it.operation.close()}
        clients.remove(binder)?.let { (owner,death) -> runtime.disconnect(owner); binder.unlinkToDeath(death,0) }
    }
    override fun onDestroy() { destroying=true;wake?.let { wake=null;WakeRuntime.controller=null;it.disarm() };promotions.clear();endForeground();unregisterReceiver(hostClosed);AudioCliHost.unregister(cli);cli.close();configuration.close(); runtime.revoke("SERVICE_STOPPED"); clients.keys.toList().forEach(::disconnect)
        if(liveHttpCreated) { liveHttp.dispatcher.executorService.shutdown(); liveHttp.connectionPool.evictAll() }
        super.onDestroy() }
}
