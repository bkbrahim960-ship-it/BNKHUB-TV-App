package com.nuvio.tv.data.music

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

enum class MusicStatus { Idle, Loading, Playing, Paused, Ended, Error }

enum class MusicRepeat { Off, All, One }

data class MusicPlaybackState(
    val queue: List<MusicItem> = emptyList(),
    val index: Int = -1,
    val status: MusicStatus = MusicStatus.Idle,
    val positionSeconds: Double = 0.0,
    val durationSeconds: Double = 0.0,
    val error: String? = null,
    /** Set when a video started, so music waits instead of playing over it. */
    val heldForVideo: Boolean = false,
    val shuffle: Boolean = false,
    val repeat: MusicRepeat = MusicRepeat.Off,
    /** Ids of tracks that came on their own (radio / autoplay), not added by the viewer. */
    val autoIds: Set<String> = emptySet(),
) {
    val current: MusicItem? get() = queue.getOrNull(index)
    val hasNext: Boolean get() = index in 0 until queue.lastIndex
    val hasPrevious: Boolean get() = index > 0
    val isActive: Boolean get() = current != null && status != MusicStatus.Idle
    val upNext: List<MusicItem> get() = if (index < 0) emptyList() else queue.drop(index + 1)
}

object MusicPlayer {
    const val PAGE_BASE_URL = "https://cinemaos.in/"
    private const val TAG = "MusicPlayer"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val json = Json { ignoreUnknownKeys = true }
    private val _state = MutableStateFlow(MusicPlaybackState())
    val state: StateFlow<MusicPlaybackState> = _state.asStateFlow()

    private var engineStarted = false
    private var pageReady = false
    private var pendingLoad: String? = null
    private var radioJob: Job? = null
    private var videoActive = false

    /** Plays [items] from [startIndex]; a single song gets YouTube Music's "up next" after it. */
    fun play(items: List<MusicItem>, startIndex: Int = 0) {
        val playable = items.filter { it.isPlayable }
        if (playable.isEmpty()) return
        errorsInARow = 0
        val start = items.getOrNull(startIndex)?.let { chosen -> playable.indexOfFirst { it.key == chosen.key } }
            ?.takeIf { it >= 0 } ?: 0
        val previous = _state.value
        _state.value = MusicPlaybackState(
            queue = playable,
            index = start,
            status = MusicStatus.Loading,
            shuffle = previous.shuffle,
            repeat = previous.repeat,
        )
        if (previous.shuffle) shuffleUpcoming()
        load(_state.value.queue[_state.value.index].id)
        if (playable.size == 1) extendWithRadio(playable[0].id)
    }

    /** Plays one track, then lets YouTube Music's radio fill in what comes next. */
    fun startRadio(track: MusicItem) {
        if (!track.isPlayable) return
        play(listOf(track))
    }

    fun toggleShuffle() {
        _state.update { it.copy(shuffle = !it.shuffle) }
        if (_state.value.shuffle) shuffleUpcoming()
    }

    fun cycleRepeat() {
        _state.update {
            it.copy(repeat = when (it.repeat) {
                MusicRepeat.Off -> MusicRepeat.All
                MusicRepeat.All -> MusicRepeat.One
                MusicRepeat.One -> MusicRepeat.Off
            })
        }
    }

    private fun shuffleUpcoming() {
        _state.update { s ->
            if (s.index < 0 || s.index >= s.queue.lastIndex) return@update s
            s.copy(queue = s.queue.take(s.index + 1) + s.queue.drop(s.index + 1).shuffled())
        }
    }

    fun addNext(track: MusicItem) {
        if (!track.isPlayable) return
        _state.update { it.withNext(track) }
        if (_state.value.current == null) playAt(0)
    }

    fun addToQueue(track: MusicItem) {
        if (!track.isPlayable) return
        _state.update { s ->
            if (s.queue.any { it.id == track.id } && s.queue.isNotEmpty()) s
            else s.copy(queue = s.queue + track, autoIds = s.autoIds - track.id)
        }
        if (_state.value.current == null) playAt(0)
    }

    fun removeAt(index: Int) {
        _state.update { s ->
            if (index !in s.queue.indices || index == s.index) return@update s
            s.copy(queue = s.queue.filterIndexed { i, _ -> i != index }, index = if (index < s.index) s.index - 1 else s.index)
        }
    }

    fun jumpTo(index: Int) = playAt(index)

    fun playVideoId(videoId: String, title: String) {
        play(listOf(MusicItem(kind = "video", id = videoId, title = title)))
    }

    fun togglePause() {
        val s = _state.value
        when (s.status) {
            MusicStatus.Playing, MusicStatus.Loading -> pause()
            MusicStatus.Paused -> resume()
            MusicStatus.Ended, MusicStatus.Error -> s.current?.let { load(it.id) }
            MusicStatus.Idle -> Unit
        }
    }

    fun pause() {
        if (!engineStarted) return
        MusicEngine.run("cmPause()")
        _state.update { if (it.status == MusicStatus.Playing || it.status == MusicStatus.Loading) it.copy(status = MusicStatus.Paused) else it }
    }

    fun resume() {
        if (videoActive) {
            _state.update { it.copy(heldForVideo = true) }
            return
        }
        if (!engineStarted) {
            val s = _state.value
            s.current?.let { load(it.id, s.positionSeconds) }
            return
        }
        // A song picked while a video was open is still waiting to load.
        pendingLoad?.let { return load(it, pendingStart) }
        MusicEngine.run("cmPlay()")
    }

    fun next() {
        val s = _state.value
        if (!s.hasNext) return
        _state.update { it.copy(index = s.index + 1, status = MusicStatus.Loading, positionSeconds = 0.0, durationSeconds = 0.0, error = null) }
        load(s.queue[s.index + 1].id)
        if (s.index + 1 == s.queue.lastIndex) extendWithRadio(s.queue[s.index + 1].id)
    }

    fun previous() {
        val s = _state.value
        if (s.positionSeconds > 5 || !s.hasPrevious) {
            seekTo(0.0)
            return
        }
        _state.update { it.copy(index = s.index - 1, status = MusicStatus.Loading, positionSeconds = 0.0, durationSeconds = 0.0, error = null) }
        load(s.queue[s.index - 1].id)
    }

    fun playAt(index: Int) {
        val s = _state.value
        if (index !in s.queue.indices) return
        errorsInARow = 0
        _state.update { it.copy(index = index, status = MusicStatus.Loading, positionSeconds = 0.0, durationSeconds = 0.0, error = null) }
        load(s.queue[index].id)
    }

    fun seekTo(seconds: Double) {
        if (!engineStarted) return
        MusicEngine.run("cmSeek(${seconds.coerceAtLeast(0.0)})")
        _state.update { it.copy(positionSeconds = seconds.coerceAtLeast(0.0)) }
    }

    fun stop() {
        radioJob?.cancel()
        if (engineStarted) MusicEngine.stop()
        engineStarted = false
        pageReady = false
        pendingLoad = null
        _state.value = MusicPlaybackState()
    }

    fun revealPlayer() {
        if (engineStarted) MusicEngine.reveal()
    }

    /** Called by the video player: music and video never play together. */
    fun onVideoPlaybackActive(active: Boolean) {
        videoActive = active
        if (active && _state.value.status == MusicStatus.Playing || active && _state.value.status == MusicStatus.Loading) {
            pause()
            _state.update { it.copy(heldForVideo = true) }
        }
        if (!active) _state.update { it.copy(heldForVideo = false) }
    }

    private var pendingStart = 0.0

    private fun load(videoId: String, startSeconds: Double = 0.0) {
        if (!YOUTUBE_VIDEO_ID.matches(videoId)) return
        if (videoActive) {
            _state.update { it.copy(status = MusicStatus.Paused, heldForVideo = true) }
            pendingLoad = videoId
            pendingStart = startSeconds
            return
        }
        if (!engineStarted) {
            pendingLoad = videoId
            pendingStart = startSeconds
            pageReady = false
            engineStarted = MusicEngine.start(PLAYER_PAGE_HTML, PAGE_BASE_URL, ::onMessage)
            if (!engineStarted) {
                _state.update { it.copy(status = MusicStatus.Error, error = MusicPlayerErrors.UNSUPPORTED) }
            }
            return
        }
        if (!pageReady) {
            pendingLoad = videoId
            pendingStart = startSeconds
            return
        }
        pendingLoad = null
        pendingStart = 0.0
        MusicEngine.run("cmLoad('$videoId', ${startSeconds.toInt().coerceAtLeast(0)})")
        MusicEngine.reveal()
    }

    private fun extendWithRadio(videoId: String) {
        radioJob?.cancel()
        radioJob = scope.launch {
            val more = try {
                MusicCatalog.upNext(videoId)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                emptyList()
            }
            _state.update { s ->
                if (s.current?.id != videoId) return@update s
                val known = s.queue.map { it.id }.toMutableSet()
                val extra = more.filter { it.isPlayable && known.add(it.id) }
                s.copy(queue = s.queue + extra, autoIds = s.autoIds + extra.map { it.id })
            }
        }
    }

    internal fun onMessage(message: String) {
        scope.launch { handleMessage(message) }
    }

    internal fun handleMessage(message: String) {
        val obj = runCatching { json.parseToJsonElement(message) as? JsonObject }.getOrNull() ?: return
        when (obj["type"]?.jsonPrimitive?.content) {
            "ready" -> {
                pageReady = true
                pendingLoad?.let { load(it, pendingStart) }
            }
            "state" -> when (obj["state"]?.jsonPrimitive?.intOrNull) {
                YT_ENDED -> {
                    _state.update { it.copy(status = MusicStatus.Ended) }
                    val s = _state.value
                    when {
                        s.repeat == MusicRepeat.One -> s.current?.let { load(it.id) }
                        s.hasNext -> next()
                        s.repeat == MusicRepeat.All && s.queue.isNotEmpty() -> playAt(0)
                    }
                }
                YT_PLAYING -> {
                    errorsInARow = 0
                    if (videoActive) {
                        MusicEngine.run("cmPause()")
                        _state.update { it.copy(status = MusicStatus.Paused, heldForVideo = true) }
                    } else {
                        _state.update { it.copy(status = MusicStatus.Playing, error = null, heldForVideo = false) }
                    }
                }
                YT_PAUSED -> _state.update { if (it.status == MusicStatus.Ended) it else it.copy(status = MusicStatus.Paused) }
                YT_BUFFERING -> _state.update { if (it.status == MusicStatus.Playing) it else it.copy(status = MusicStatus.Loading) }
            }
            "time" -> {
                val t = obj["t"]?.jsonPrimitive?.doubleOrNull ?: return
                val d = obj["d"]?.jsonPrimitive?.doubleOrNull ?: 0.0
                _state.update { it.copy(positionSeconds = t, durationSeconds = if (d > 0) d else it.durationSeconds) }
            }
            "error" -> {
                val code = obj["code"]?.jsonPrimitive?.intOrNull ?: -1
                val current = _state.value.current
                // YouTube's player sometimes reports a one-off playback error (5) after a pause;
                // reloading the song where it stopped clears it. Try again only once the song has
                // played on for a while, so a song that keeps failing at one spot doesn't loop.
                val position = _state.value.positionSeconds
                if (code == YT_HTML5_ERROR && current != null &&
                    (retriedVideoId != current.id || position > retriedAtSeconds + RETRY_AGAIN_AFTER_SECONDS)
                ) {
                    retriedVideoId = current.id
                    retriedAtSeconds = position
                    Log.w(TAG, "YouTube player error 5, reloading the song once")
                    load(current.id, _state.value.positionSeconds)
                    return
                }
                _state.update { it.copy(status = MusicStatus.Error, error = MusicPlayerErrors.forCode(code)) }
                Log.w(TAG, "YouTube player error $code")
                // Skip a song that won't play, but stop after a few so a whole queue isn't run through.
                errorsInARow++
                if (_state.value.hasNext && errorsInARow < MAX_ERRORS_IN_A_ROW) next()
            }
            "meta" -> {
                val id = obj["id"]?.jsonPrimitive?.content.orEmpty()
                val title = obj["title"]?.jsonPrimitive?.content.orEmpty()
                val author = obj["author"]?.jsonPrimitive?.content.orEmpty()
                if (title.isBlank()) return
                // Pasted links arrive without a name: fill it in from YouTube's player.
                _state.update { s ->
                    val i = s.queue.indexOfFirst { it.id == id && it.artists.isEmpty() && it.subtitle.isNullOrBlank() }
                    if (i < 0) s else s.copy(queue = s.queue.toMutableList().also { q ->
                        q[i] = q[i].copy(title = title, subtitle = author.ifBlank { null }, thumbnail = q[i].thumbnail ?: "https://i.ytimg.com/vi/$id/hqdefault.jpg")
                    })
                }
            }
            "loadError" -> _state.update { it.copy(status = MusicStatus.Error, error = MusicPlayerErrors.LOAD_FAILED) }
            "closed" -> {
                engineStarted = false
                pageReady = false
                pendingLoad = null
                _state.update { if (it.current != null) it.copy(status = MusicStatus.Paused) else MusicPlaybackState() }
            }
        }
    }

    private const val YT_ENDED = 0
    private const val YT_PLAYING = 1
    private const val YT_PAUSED = 2
    private const val YT_BUFFERING = 3
    private const val YT_HTML5_ERROR = 5
    private const val MAX_ERRORS_IN_A_ROW = 4
    private const val RETRY_AGAIN_AFTER_SECONDS = 30.0
    private var retriedVideoId: String? = null
    private var retriedAtSeconds = 0.0
    private var errorsInARow = 0
}

/** [track] moved or added to play right after the current song, which stays the current one. */
internal fun MusicPlaybackState.withNext(track: MusicItem): MusicPlaybackState {
    if (current?.id == track.id) return this
    // Taking the song out from before the current one moves the current one up.
    val at = index - queue.take(index.coerceAtLeast(0)).count { it.id == track.id }
    val tracks = queue.filterNot { it.id == track.id }.toMutableList()
    tracks.add((at + 1).coerceIn(0, tracks.size), track)
    return copy(queue = tracks, autoIds = autoIds - track.id, index = at)
}

object MusicPlayerErrors {
    const val UNSUPPORTED = "unsupported"
    const val LOAD_FAILED = "load_failed"
    const val NOT_EMBEDDABLE = "not_embeddable"
    const val REMOVED = "removed"
    const val GENERIC = "generic"

    fun forCode(code: Int): String = when (code) {
        101, 150, 153 -> NOT_EMBEDDABLE
        100 -> REMOVED
        else -> GENERIC
    }
}

/** YouTube's official IFrame Player API, driven by the app through the cm* calls. */
internal val PLAYER_PAGE_HTML = """<!doctype html>
<html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>CinemaOS Music</title>
<style>html,body{margin:0;height:100%;background:#000;overflow:hidden}#p{width:100%;height:100%;border:0}</style>
</head><body><div id="p"></div>
<script>
function post(o){var s=JSON.stringify(o);try{
 if(window.CinemaMusic&&window.CinemaMusic.post){window.CinemaMusic.post(s);return;}
 if(window.webkit&&window.webkit.messageHandlers&&window.webkit.messageHandlers.music){window.webkit.messageHandlers.music.postMessage(s);return;}
 if(window.chrome&&window.chrome.webview){window.chrome.webview.postMessage(s);}
}catch(e){}}
var pl=null,ready=false;
function onYouTubeIframeAPIReady(){
 pl=new YT.Player('p',{width:'100%',height:'100%',
  playerVars:{autoplay:1,playsinline:1,rel:0,fs:0,origin:location.origin},
  events:{onReady:function(){ready=true;post({type:'ready'});},
   onStateChange:function(e){post({type:'state',state:e.data});
    if(e.data===1&&pl.getVideoData){var v=pl.getVideoData()||{};post({type:'meta',id:v.video_id||'',title:v.title||'',author:v.author||''});}},
   onError:function(e){post({type:'error',code:e.data});}}});
}
window.cmLoad=function(id,start){if(pl&&ready){pl.loadVideoById({videoId:id,startSeconds:start||0});}};
window.cmPlay=function(){if(pl&&ready)pl.playVideo();};
window.cmPause=function(){if(pl&&ready)pl.pauseVideo();};
window.cmSeek=function(s){if(pl&&ready)pl.seekTo(s,true);};
window.cmVolume=function(v){if(pl&&ready)pl.setVolume(v);};
setInterval(function(){if(pl&&ready&&pl.getCurrentTime){post({type:'time',t:pl.getCurrentTime()||0,d:pl.getDuration()||0});}},1000);
</script>
<script src="https://www.youtube.com/iframe_api" onerror="post({type:'loadError'})"></script>
</body></html>"""
