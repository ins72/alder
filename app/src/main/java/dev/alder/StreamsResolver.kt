package dev.alder

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.exoplayer.audio.AudioCapabilities
import java.util.concurrent.Executor

interface Cancellable {
    fun cancel()
}

internal data class PlaybackSource(val stream: Stream, val language: String? = null)

// Passthrough accessors so player code written against Stream keeps working with a PlaybackSource list.
internal val PlaybackSource.title: String get() = stream.title
internal val PlaybackSource.description: String get() = stream.description
internal val PlaybackSource.url: String get() = stream.url
internal val PlaybackSource.headers: Map<String, String> get() = stream.headers
internal val PlaybackSource.size: Long get() = stream.size
internal val PlaybackSource.filename: String? get() = stream.filename
internal val PlaybackSource.torrent: TorrentSource? get() = stream.torrent
internal val PlaybackSource.isVideo: Boolean get() = stream.isVideo
internal val PlaybackSource.label: String get() = stream.label
internal val PlaybackSource.opensAtOnce: Boolean get() = stream.opensAtOnce
internal val PlaybackSource.height: Int get() = stream.height
internal val PlaybackSource.audioLanguages: Set<String> get() = stream.audioLanguages

object StreamsResolver {
    const val TRY = 3

    fun rank(
        context: Context,
        streams: List<Stream>,
        videoId: String,
        metaId: String?,
        maxHeight: Int = 0,
        priority: (Stream) -> Int = { 0 }
    ): List<Stream> {
        val prefs = context.getSharedPreferences("sources", Context.MODE_PRIVATE)
        val file = prefs.getString("file:$videoId", null)
        val binge = metaId?.let { prefs.getString("binge:$it", null) }
        val tv = Device.of(context)
        return rank(streams, tv, Settings.displayHeight(context), file, binge, maxHeight > 0, preference(context), priority)
    }

    internal fun rank(
        streams: List<Stream>,
        tv: Device,
        displayOverride: Int,
        file: String?,
        binge: String?,
        lower: Boolean,
        prefer: (Stream) -> Int,
        priority: (Stream) -> Int = { 0 }
    ): List<Stream> {
        val displayHeight = if (displayOverride > 0) displayOverride else tv.height
        // Source add-on priority is the primary key (StreamIMDb > direct > House > other add-ons > Moviebox API):
        // a higher-priority source is always tried before a lower one, whatever its quality. The rest break ties.
        // P2P after every direct or debrid source: peers start slower and can't be checked first.
        // A P2P source its add-on says nobody shares (👤 0) can't start: after every other.
        return streams.sortedWith(compareBy<Stream> { priority(it) }
            .thenBy { it.torrent != null }
            .thenBy { it.torrent != null && it.seeders == 0 }
            .thenByDescending { if (lower) it.height else 0 }
            .thenByDescending { file != null && it.filename == file }
            .thenByDescending { binge != null && it.bingeGroup == binge }
            .thenBy { it.awkward }
            .thenBy { it.dolbyVisionOnly && !tv.dolbyVision }
            .thenByDescending { it.fit(tv, displayHeight) }
            .thenByDescending(prefer)
            // Among equally preferred sources, the sharpest picture the TV can show, not the add-on's first.
            .thenByDescending { if (it.height <= displayHeight) it.height else 0 }
            .thenByDescending { if (it.torrent != null) it.seeders ?: 0 else 0 })
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun preference(context: Context): (Stream) -> Int {
        val release = Settings.release(context)
        val hdr = Settings.hdrPref(context)
        val dub = Settings.dub(context)
        val language = Settings.audioLanguage(context)
        val audio = if (Settings.decodeAudio(context)) null else AudioCapabilities.getCapabilities(context, AudioAttributes.DEFAULT, null)
        val trueHd = audio?.supportsEncoding(C.ENCODING_DOLBY_TRUEHD) == true
        val dtsHd = audio?.supportsEncoding(C.ENCODING_DTS_HD) == true
        return { s ->
            when (release) {
                "remux" -> if (s.remux) 3 else if (s.bluray) 1 else 0
                "encode" -> if (s.remux) -2 else if (s.bluray || s.web) 2 else 0
                "web" -> if (s.web && !s.remux) 2 else if (s.remux) -2 else 0
                else -> 0
            } + when (hdr) {
                "dv" -> if (s.dolbyVision) 2 else if (s.hdr) 1 else 0
                "hdr10" -> if (s.hdr) 2 else 0
                else -> 0
            } + when (dub) {
                "original" -> if (s.dubbed) -2 else 0
                "mine" -> if (s.mentions(language)) 2 else if (s.multiAudio && s.audioLanguages.isEmpty()) 1 else 0
                else -> 0
            } + if ((trueHd && s.trueHdAudio) || (dtsHd && s.dtsHdAudio)) 1 else 0
        }
    }

    fun wanted(context: Context, s: Stream, maxHeight: Int = 0): Boolean {
        val limitHeight = maxHeight.takeIf { it > 0 } ?: Settings.maxHeight(context)
        val maxBytes = Settings.maxSizeGb(context) * 1_073_741_824L
        return (limitHeight == 0 || s.height == 0 || s.height <= limitHeight) &&
            (maxBytes == 0L || s.size == 0L || s.size <= maxBytes) &&
            (Settings.hdr(context) || !s.isHdr) && !s.cam
    }

    internal fun automaticLanguages(context: Context, metaId: String?): List<String> =
        if (Settings.dub(context) == "mine") languageOrder(Settings.preferredAudio(context, metaId), Settings.fallbackAudio(context))
        else emptyList()

    internal fun languageOrder(preferred: String, fallback: String): List<String> =
        if (fallback.isEmpty()) listOf(preferred) else listOf(preferred, fallback, "en").distinctBy(Languages::base)

    internal fun matchesAutomaticLanguage(stream: Stream, language: String): Boolean =
        Languages.base(language) in stream.audioLanguages ||
            (Languages.base(language) == "en" && stream.audioLanguages.isEmpty())

    internal fun playbackQueue(ranked: List<Stream>, languages: List<String>): List<PlaybackSource> =
        if (languages.isEmpty()) ranked.take(TRY).map { PlaybackSource(it) }
        else languages.flatMap { language ->
            ranked.filter { matchesAutomaticLanguage(it, language) }.map { PlaybackSource(it, language) }
        }

    /**
     * Stream add-ons for [type] and [videoId]: the active profile's [own] add-ons first, then [lent] household
     * add-ons whose transport URL and id do not match an own add-on so a lender config never shadows own settings.
     */
    internal fun mergeStreamAddons(own: List<Addon>, lent: List<Addon>, type: String, videoId: String): List<Addon> {
        val ownServing = own.filter { it.serves("stream", type, videoId) }
        val household = lent.filter { it.serves("stream", type, videoId) }.distinctBy { it.id }
        return ownServing + household.filterNot { h ->
            ownServing.any {
                (it.transportUrl.isNotEmpty() && it.transportUrl == h.transportUrl) ||
                    (it.id.isNotEmpty() && it.id == h.id)
            }
        }
    }

    internal fun resolve(
        context: Context,
        type: String,
        videoId: String,
        metaId: String,
        authKey: String?,
        title: String? = null,
        maxHeight: Int = 0,
        executor: Executor = Screen.pool,
        mainHandler: Handler = Handler(Looper.getMainLooper()),
        onPreferredReady: (List<PlaybackSource>) -> Unit,
        onReady: (List<PlaybackSource>) -> Unit,
        onFallback: () -> Unit
    ): Cancellable {
        val key = authKey ?: run {
            mainHandler.post(onFallback)
            return object : Cancellable { override fun cancel() {} }
        }

        var canceled = false
        var started = false
        var preferredStarted = false
        var waitingForEarlier = false
        val tv = Device.of(context)
        val languages = automaticLanguages(context, metaId)
        val eligible: (Stream) -> Boolean = { it.isVideo && it.playableOn(tv) && wanted(context, it, maxHeight) }

        val cancellable = object : Cancellable {
            override fun cancel() {
                canceled = true
            }
        }

        val lenders = Profiles.streamLenders(context)

        executor.execute {
            if (canceled) return@execute
            val res = runCatching {
                // Strict source priority on every load/switch: StreamIMDb (HouseAddon) first, then MovieboxDirect
                // (host-direct), then the rest of the user's add-ons; the Moviebox API is the last resort.
                fun isStreamImdb(a: Addon) = a.id == "org.local.streamimdb" ||
                    a.name.contains("streamimdb", true) || a.transportUrl.contains("thehouseofthemaster", true)
                val others = Stremio.addons(key).filterNot { isStreamImdb(it) }
                val own = (listOf(HouseAddon(), MovieboxDirectAddon()) + others + MovieboxAddon()).filter { it.providesStreams }
                val lent = lenders.flatMap { lender ->
                    runCatching {
                        (Stremio.savedAddons(lender.authKey) ?: Stremio.addons(lender.authKey)).filter { it.shareable }
                    }.getOrDefault(emptyList())
                }
                mergeStreamAddons(own, lent, type, videoId)
            }

            val addons = res.getOrNull().orEmpty()
            if (addons.isEmpty()) {
                mainHandler.post { if (!canceled) onFallback() }
                return@execute
            }

            val answers = arrayOfNulls<List<Stream>>(addons.size)

            // Each stream's source add-on priority (its index in the ordered add-on list): lower is higher priority.
            val streamPriority = java.util.IdentityHashMap<Stream, Int>()
            fun priorityOf(s: Stream): Int = streamPriority[s] ?: addons.size
            fun rebuildPriority() {
                streamPriority.clear()
                answers.forEachIndexed { i, list -> list?.forEach { streamPriority[it] = i } }
            }

            fun tryStart(allowGaps: Boolean = false) {
                if (canceled || started) return
                val pending = answers.any { it == null }
                val preferredOnly = pending && languages.isNotEmpty()
                if (preferredOnly && preferredStarted) return
                val ready = readyStreams(answers, allowGaps)
                rebuildPriority()
                val ranked = rank(context, ready.filter(eligible), videoId, metaId, maxHeight, priority = ::priorityOf)
                // A known preferred-language source can start now. Fallbacks wait for every add-on.
                if (preferredOnly) {
                    val preferred = playbackQueue(ranked, languages.take(1))
                    if (preferred.isEmpty()) return
                    preferredStarted = true
                    onPreferredReady(preferred)
                    return
                }
                val best = playbackQueue(ranked, languages)
                if (best.isEmpty() && pending) return
                if (best.isEmpty()) {
                    started = true
                    onFallback()
                    return
                }
                started = true
                // Keep EVERY built-in (Alder / operator-brand-named) stream plus the top TRY from other add-ons, in
                // ranked order. The player builds its audio-language modal and per-language quality ladder from this
                // list, so trimming to TRY hid every dub and resolution past the third row (Portuguese and a film's
                // 1080p release were invisible when the built-in source's 480p/360p filled the first rows). The
                // built-in source is one film's full dub/quality set, so all of it is offered; external add-ons stay
                // capped. Playback still starts at the best row and only advances on a real failure.
                val brand = internalSourceName(context)
                var others = 0
                val keep = best.filter { it.stream.title == brand || others++ < TRY }.toMutableList()
                // The player builds its Audio-tab language list from these sources, but the Sources page shows the
                // full ranked set. Carry one best source per language (and the untagged/"Original" group) so every
                // dub the sources name reaches the modal — otherwise dubs past the TRY cap were invisible there.
                fun langKeys(s: Stream): Set<String> = s.audioLanguages.ifEmpty { setOf("") }.toSet()
                val covered = keep.flatMap { langKeys(it.stream) }.toMutableSet()
                val have = keep.map { it.stream }.toMutableSet()
                for (s in ranked) {
                    val keys = langKeys(s)
                    if (keys.any { it !in covered } && have.add(s)) {
                        keep.add(PlaybackSource(s))
                        covered.addAll(keys)
                    }
                }
                onReady(keep)
            }

            addons.forEachIndexed { i, addon ->
                executor.execute {
                    if (canceled) return@execute
                    // Thread the title through to MovieboxDirectAddon so it can search Moviebox by
                    // title directly (no Cinemeta lookup needed — 100% direct to Moviebox hosts).
                    if (addon is MovieboxDirectAddon) addon.title = title
                    val streamsResult = runCatching {
                        addon.streams(type, videoId, allowTorrents = languages.isNotEmpty() && supportsTorrentPlayback)
                    }
                    mainHandler.post {
                        if (canceled) return@post
                        answers[i] = streamsResult.getOrNull()?.playable.orEmpty()
                        // Any add-on that answers after playback already started (on the untagged base or a
                        // preferred dub): hand its streams to the player now so the Audio tab lists every
                        // language as soon as that add-on responds, instead of waiting for the slowest add-on
                        // to finish. The player de-dupes and only refreshes the open options panel — no reload.
                        if (started) {
                            rebuildPriority()
                            val late = rank(context, readyStreams(answers, true).filter(eligible), videoId, metaId, maxHeight, priority = ::priorityOf)
                            if (late.isNotEmpty()) onReady(late.map { PlaybackSource(it) })
                        }
                        if (answers.all { it != null }) {
                            tryStart(allowGaps = true)
                        } else {
                            tryStart(allowGaps = false)
                            val preferred = languages.firstOrNull()
                            if (!started && !preferredStarted && !waitingForEarlier && readyStreams(answers, true).any {
                                eligible(it) && (preferred == null || matchesAutomaticLanguage(it, preferred))
                            }) {
                                waitingForEarlier = true
                                // Wait for the built-in Moviebox/House source before starting on a partial list: it is
                                // the one carrying the film's dubs and 1080p ladder, and it is slower than the others.
                                // Starting on the fast add-on's untagged streams first froze the player's audio menu on
                                // "English + Italian" and hid every dub. A hard cap still starts if a built-in hangs.
                                // Wait for MovieboxDirect (the dub carrier) specifically: HouseAddon's base is untagged,
                                // so starting on it alone froze the Audio tab on one language. A hard cap still starts.
                                val brandPending = addons.withIndex().any { (i, a) ->
                                    (a is MovieboxDirectAddon || a is MovieboxAddon) && answers[i] == null
                                }
                                mainHandler.postDelayed({ tryStart(allowGaps = true) }, if (brandPending) 3_000L else 800L)
                            }
                        }
                    }
                }
            }
        }

        return cancellable
    }
}
