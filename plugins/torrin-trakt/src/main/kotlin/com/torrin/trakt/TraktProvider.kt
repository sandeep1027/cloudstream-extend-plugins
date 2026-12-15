package com.torrin.trakt

import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageData
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.metaproviders.tmdbApiKeyOverride
import com.lagradost.cloudstream3.metaproviders.traktApiKeyOverride
import com.lagradost.cloudstream3.ProviderType
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.VPNStatus
import com.lagradost.cloudstream3.syncproviders.SyncIdName
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.LoadResponse.Companion.addImdbId
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.AppUtils
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Torrin Trakt — latest releases discovered through the public Trakt calendar,
 * with debrid playback.
 *
 * Discovery:
 *  - Curated "Trending" dashboard rows (movies & TV) baked into the plugin
 *  - "Latest Movies" / "Latest Episodes" rows from the Trakt this-week
 *    calendars (https://trakt.tv) — the public API requires a client id
 *    (Settings → Player → Metadata); without it these rows stay hidden
 *  - Live search through IMDB's public suggestion API (no key)
 *
 * Streams:
 *  - Resolves any IMDb id into magnet links through the public Torrentio
 *    instance (no key)
 *
 * Playback:
 *  - Emits MAGNET extractor links, one entry per enabled debrid: each
 *    quality tier is listed as a "Torrin" variant and a "TorBox" variant
 *    (carrying a `cs_debrid` hint). The app tries the hinted debrid first
 *    and falls back to the other, so the user picks which debrid plays.
 *  - Multi-file releases carry a `cs_file=<index>` hint so the exact
 *    episode file is selected.
 */
class TraktProvider : MainAPI() {

    override var name = "Torrin Trakt"
    override var mainUrl = "https://trakt.torrin.app"

    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)
    override val supportedSyncNames = setOf(SyncIdName.Imdb)
    override val providerType = ProviderType.DirectProvider
    override val vpnStatus = VPNStatus.None

    override val mainPage = listOf(
        MainPageData("Trending Movies", DATA_MOVIES),
        MainPageData("Trending TV Shows", DATA_TV),
        MainPageData("Latest Movies", DATA_LATEST_MOVIES),
        MainPageData("Latest Episodes", DATA_LATEST_EPISODES)
    )

    // ----------------------------------------------------------------- pages

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        val items: List<SearchResponse> = when (request.data) {
            DATA_MOVIES -> Curated.MOVIES.map { it.toSearchResult(this) }
            DATA_TV -> Curated.TV.map { it.toSearchResult(this) }
            DATA_LATEST_MOVIES, DATA_LATEST_EPISODES ->
                latestFromTrakt(request.data, page).map { it.toSearchResult(this) }
            else -> return null
        }
        if (items.isEmpty()) return null
        // Latest rows support pagination
        val hasNext = request.data in listOf(DATA_LATEST_MOVIES, DATA_LATEST_EPISODES)
        return newHomePageResponse(request.name, items, hasNext)
    }

    // --------------------------------------------- latest rows (Trakt)
    //
    // Trakt's public this-week calendars. Fetches the requested page
    // dynamically (no caching) so pagination returns fresh content.

    private data class LatestItem(
        val imdbId: String,
        val type: String, // "movie" | "tv"
        val name: String,
        val year: Int?,
        val poster: String?
    )

    private suspend fun latestFromTrakt(key: String, page: Int): List<LatestItem> {
        // The Trakt calendar API needs a client id; without one the rows
        // simply stay hidden.
        if (traktClientId.isBlank()) return emptyList()

        return when (key) {
            DATA_LATEST_MOVIES -> {
                // This-week movie releases, deduped by IMDb id (a title can appear
                // more than once in the week list).
                val seenMovies = HashSet<String>()
                traktMoviesPage(page)
                    .mapNotNull { entry ->
                        val movie = entry.movie ?: return@mapNotNull null
                        val imdbId = movie.ids?.imdb?.takeIf { it.startsWith("tt") } ?: return@mapNotNull null
                        val title = movie.title?.trim().orEmpty()
                        if (title.isEmpty()) return@mapNotNull null
                        LatestItem(imdbId, "movie", title, movie.year, posterOf(movie.images))
                    }
                    .filter { latest -> seenMovies.add(latest.imdbId) }
                    .take(MAX_ROW_SIZE)
            }
            DATA_LATEST_EPISODES -> {
                // This-week episodes, grouped to one card per show.
                val seenShows = HashSet<String>()
                traktEpisodesPage(page)
                    .mapNotNull { entry ->
                        val show = entry.show ?: return@mapNotNull null
                        val imdbId = show.ids?.imdb?.takeIf { it.startsWith("tt") } ?: return@mapNotNull null
                        val title = show.title?.trim().orEmpty()
                        if (title.isEmpty()) return@mapNotNull null
                        LatestItem(imdbId, "tv", title, show.year, posterOf(show.images))
                    }
                    .filter { latest -> seenShows.add(latest.imdbId) }
                    .take(MAX_ROW_SIZE)
            }
            else -> emptyList()
        }
    }

    private suspend fun traktMoviesPage(page: Int): List<TraktMovieEntry> {
        val response = runCatching {
            app.get(url = "$TRAKT_BASE/calendars/movies/this-week?page=$page&limit=$MAX_ROW_SIZE", headers = TRAKT_HEADERS)
        }.getOrNull()
        if (response == null || !response.isSuccessful) return emptyList()
        return runCatching {
            AppUtils.parseJson<List<TraktMovieEntry>>(response.text)
        }.getOrNull().orEmpty()
    }

    private suspend fun traktEpisodesPage(page: Int): List<TraktShowEntry> {
        val response = runCatching {
            app.get(url = "$TRAKT_BASE/calendars/shows/this-week?page=$page&limit=$MAX_ROW_SIZE", headers = TRAKT_HEADERS)
        }.getOrNull()
        if (response == null || !response.isSuccessful) return emptyList()
        return runCatching {
            AppUtils.parseJson<List<TraktShowEntry>>(response.text)
        }.getOrNull().orEmpty()
    }

    /** Trakt-sourced dashboard card -> content url. */
    private fun LatestItem.toSearchResult(api: MainAPI): SearchResponse {
        return if (type == "tv") {
            api.newTvSeriesSearchResponse(name, contentUrl(imdbId, name)) {
                posterUrl = poster
                year = year
            }
        } else {
            api.newMovieSearchResponse(name, contentUrl(imdbId, name)) {
                posterUrl = poster
                year = year
            }
        }
    }

    // ---------------------------------------------------------------- search

    override suspend fun quickSearch(query: String): List<SearchResponse>? =
        search(query)

    override suspend fun search(query: String): List<SearchResponse>? {
        val q = query.trim()
        if (q.isEmpty()) return null
        val letter = q.first().lowercaseChar().toString()
        val encoded = encodePath(q)
        val response = imdbSuggest(letter, encoded) ?: return null
        val seen = HashSet<String>()
        return response.d.asSequence()
            .filter {
                it.id?.startsWith("tt") == true &&
                    (it.qid == "title" || it.qid == "tvSeries")
            }
            .take(MAX_SEARCH_RESULTS)
            .mapNotNull { item ->
                val id = item.id ?: return@mapNotNull null
                if (!seen.add(id)) return@mapNotNull null
                val title = item.l?.trim().orEmpty()
                if (title.isEmpty()) return@mapNotNull null
                if (item.qid == "tvSeries") {
                    newTvSeriesSearchResponse(title, contentUrl(id, title)) {
                        posterUrl = item.i?.imageUrl
                        year = item.y?.toIntOrNull()
                    }
                } else {
                    newMovieSearchResponse(title, contentUrl(id, title)) {
                        posterUrl = item.i?.imageUrl
                        year = item.y?.toIntOrNull()
                    }
                }
            }
            .toList()
    }

    // ----------------------------------------------------------------- load

    override suspend fun load(url: String): LoadResponse? {
        val parsed = parseUrl(url) ?: return null
        val tt = parsed.first
        val nameHint = parsed.second

        // Probe the movie endpoint first; if it returns per-episode files the
        // id is a series, so fetch the dedicated series endpoint.
        val movieStreams = runCatching { fetchTorrentio("movie", tt) }.getOrNull()
        val isSeries = movieStreams?.any { looksLikeEpisode(it) } == true
        val seriesStreams =
            if (isSeries) runCatching { fetchTorrentio("series", tt) }.getOrNull() else null

        val meta = resolveMeta(tt, nameHint, movieStreams, seriesStreams)

        if (isSeries) {
            val episodes = buildEpisodes(seriesStreams ?: movieStreams.orEmpty(), meta)
            return newTvSeriesLoadResponse(meta.name, url, TvType.TvSeries, episodes) {
                posterUrl = meta.poster
                backgroundPosterUrl = meta.poster
                year = meta.year
                plot = meta.synopsis
                addImdbId(tt)
            }
        }

        return newMovieLoadResponse(meta.name, url, TvType.Movie, "m:$tt") {
            posterUrl = meta.poster
            backgroundPosterUrl = meta.poster
            year = meta.year
            plot = meta.synopsis
            addImdbId(tt)
        }
    }

    // ------------------------------------------------------------ loadLinks
    //
    // Every quality tier (movie) and every episode (series) is emitted once
    // per debrid: a "Torrin" entry and a "TorBox" entry, each carrying a
    // cs_debrid hint. The player tries the hinted debrid first and falls back
    // to the other enabled one, so with both enabled the user gets an
    // explicit choice; with only one enabled the other entry simply resolves
    // through the enabled one.

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        if (data.startsWith("m:")) {
            // Full title -> resolve the best magnet per quality tier.
            val tt = data.removePrefix("m:")
            val streams = runCatching { fetchTorrentio("movie", tt) }.getOrNull().orEmpty()
            val bestPerQuality = LinkedHashMap<String, TorrentioStream>()
            for (s in streams) {
                if (s.infoHash.isNullOrBlank()) continue
                val label = qualityLabel(s)
                val current = bestPerQuality[label]
                if (current == null || seeders(s) > seeders(current)) {
                    bestPerQuality[label] = s
                }
            }
            var emitted = 0
            for ((label, s) in bestPerQuality.entries
                .sortedByDescending { (label, s) -> qualityValue(label) * 100_000L + seeders(s) }
            ) {
                for (debrid in DEBRIDS) {
                    if (emitted >= MAX_MOVIE_LINKS) return true
                    callback(magnetLink(s, label, debrid))
                    emitted++
                }
            }
            return emitted > 0
        }

        // Episode data: "infoHash|fileIdx|quality|size|seeders|source|season|episode"
        // (the last two are absent in data saved by older versions)
        val parts = data.split("|")
        val infoHash = parts.getOrNull(0).orEmpty()
        val fileIdx = parts.getOrNull(1)?.toIntOrNull()
        val label = parts.getOrNull(2).orEmpty()
        val size = parts.getOrNull(3).orEmpty()
        val seedCount = parts.getOrNull(4).orEmpty()
        val source = parts.getOrNull(5).orEmpty()
        val season = parts.getOrNull(6)?.toIntOrNull()
        val episode = parts.getOrNull(7)?.toIntOrNull()
        if (infoHash.length !in 32..64) return false
        val details = listOfNotNull(
            label.takeIf { it.isNotBlank() },
            size.takeIf { it.isNotBlank() },
            seedCount.takeIf { it.isNotBlank() && it != "0" }?.let { "$it seeders" },
            source.takeIf { it.isNotBlank() }
        ).joinToString(" • ")
        for (debrid in DEBRIDS) {
            callback(
                newExtractorLink(
                    source = name,
                    name = "• $debrid • ${details.ifBlank { "Torrent stream" }}",
                    url = magnet(infoHash, fileIdx, debrid, season, episode),
                    type = ExtractorLinkType.MAGNET
                ) {
                    quality = qualityValue(label)
                }
            )
        }
        return true
    }

    // --------------------------------------------------------- deep linking

    override suspend fun getLoadUrl(name: SyncIdName, id: String): String? {
        if (name != SyncIdName.Imdb || !id.startsWith("tt")) return null
        return "$mainUrl/$id"
    }

    // -------------------------------------------------------------- helpers

    private data class Meta(
        val name: String,
        val year: Int?,
        val poster: String?,
        val synopsis: String?
    )

    private fun CuratedItem.toSearchResult(api: MainAPI): SearchResponse {
        val item = this
        return if (item.type == TYPE_TV) {
            api.newTvSeriesSearchResponse(item.name, contentUrl(item.id, item.name)) {
                posterUrl = item.poster
                year = item.year
            }
        } else {
            api.newMovieSearchResponse(item.name, contentUrl(item.id, item.name)) {
                posterUrl = item.poster
                year = item.year
            }
        }
    }

    /** Absolute content url: {mainUrl}/{tt}/{title} */
    private fun contentUrl(id: String, title: String): String =
        "$mainUrl/$id/${encodePath(title)}"

    /**
     * Extracts the id key and (optionally) the title back out of a content
     * url. Returns null when the url does not point at a known title.
     */
    private fun parseUrl(url: String): Pair<String, String?>? {
        val tail = url.substringAfter("trakt.torrin.app/", url)
        val parts = tail.split('/').filter { it.isNotEmpty() }
        val tt = parts.firstOrNull { it.startsWith("tt") } ?: return null
        val encoded = parts.drop(1).joinToString("/")
        return tt to decodeEncoded(encoded)
    }

    private fun decodeEncoded(encoded: String): String? =
        if (encoded.isEmpty()) null
        else runCatching { URLDecoder.decode(encoded, "UTF-8") }.getOrNull() ?: encoded

    private suspend fun imdbSuggest(letter: String, encodedQuery: String): ImdbSuggestResponse? {
        val response = runCatching {
            app.get(
                url = IMDB_SUGGEST.format(letter, encodedQuery),
                headers = HEADERS
            )
        }.getOrNull()
        if (response == null || !response.isSuccessful) return null
        return runCatching { AppUtils.parseJson<ImdbSuggestResponse>(response.text) }
            .getOrNull()
    }

    private suspend fun fetchTorrentio(kind: String, tt: String): List<TorrentioStream> {
        val response = runCatching {
            app.get(
                url = TORRENTIO_STREAM.format(kind, tt),
                headers = HEADERS
            )
        }.getOrNull()
        if (response == null || !response.isSuccessful) return emptyList()
        return runCatching { AppUtils.parseJson<TorrentioResponse>(response.text) }
            .getOrNull()?.streams
            .orEmpty()
    }

    private suspend fun fetchTmdbFind(tt: String): TmdbFindResponse? {
        // Maps an IMDb id to a TMDB id (+ cast). external_source=imdb_id.
        val key = TMDB_API_KEY ?: return null
        val url = "$TMDB_BASE/find/$tt?api_key=$key&external_source=imdb_id"
        val response = runCatching { app.get(url = url, headers = HEADERS) }.getOrNull()
        if (response == null || !response.isSuccessful) return null
        return runCatching { AppUtils.parseJson<TmdbFindResponse>(response.text) }.getOrNull()
    }

    private suspend fun fetchTmdbMedia(kind: String, id: Int): TmdbMedia? {
        // kind = "movie" | "tv". Returns overview, poster_path, release date.
        val key = TMDB_API_KEY ?: return null
        val url = "$TMDB_BASE/$kind/$id?api_key=$key"
        val response = runCatching { app.get(url = url, headers = HEADERS) }.getOrNull()
        if (response == null || !response.isSuccessful) return null
        return runCatching { AppUtils.parseJson<TmdbMedia>(response.text) }.getOrNull()
    }

    /**
     * Metadata for a title. Prefers TMDB (authoritative plot/poster/year,
     * resolved from the IMDb id); falls back to the IMDB suggestion entry when
     * the url carried the title, then to the torrent catalog's own title line.
     */
    private suspend fun resolveMeta(
        tt: String,
        nameHint: String?,
        movieStreams: List<TorrentioStream>?,
        seriesStreams: List<TorrentioStream>?
    ): Meta {
        // 1. TMDB — plot (overview), poster, year. Two calls (Find → Details).
        val find = runCatching { fetchTmdbFind(tt) }.getOrNull()
        val tmdbId = when {
            seriesStreams != null -> find?.tv_results?.firstOrNull()
            find?.tv_results?.isNotEmpty() == true && find.movie_results.isEmpty() -> find.tv_results.firstOrNull()
            else -> find?.movie_results?.firstOrNull()
        }
        if (tmdbId != null) {
            val isSeries = seriesStreams != null ||
                (find?.tv_results?.isNotEmpty() == true && find.movie_results.isEmpty())
            val media = runCatching {
                fetchTmdbMedia(if (isSeries) "tv" else "movie", tmdbId.id)
            }.getOrNull()
            val title = media?.title ?: media?.name
            val yearRaw = media?.release_date ?: media?.first_air_date
            val poster = media?.poster_path?.let { if (it.startsWith("/")) "$TMDB_IMAGE_BASE$it" else it }
            if (!title.isNullOrBlank()) {
                return Meta(
                    name = title.trim(),
                    year = yearRaw?.substringBefore('-')?.toIntOrNull(),
                    poster = poster,
                    synopsis = media?.overview?.takeIf { it.isNotBlank() }
                )
            }
        }

        // 2. IMDB suggestion — poster, year, synopsis, when the url carried the
        //    title (cheap single call).
        if (!nameHint.isNullOrBlank()) {
            val letter = nameHint.trim().first().lowercaseChar().toString()
            val match = imdbSuggest(letter, encodePath(nameHint.trim()))
                ?.d?.firstOrNull { it.id == tt }
            if (match != null && !match.l.isNullOrBlank()) {
                return Meta(
                    name = match.l.trim(),
                    year = match.y?.toIntOrNull(),
                    poster = match.i?.imageUrl,
                    synopsis = if (match.qid == "title") match.s?.takeIf { it.isNotBlank() } else null
                )
            }
        }

        // 3. Torrent catalog's own title line.
        val first = (movieStreams ?: seriesStreams)?.firstOrNull()
        val fallbackTitle = first?.title?.lineSequence()?.firstOrNull()?.trim()
        return Meta(fallbackTitle ?: "Torrent $tt", null, null, null)
    }

    private fun looksLikeEpisode(stream: TorrentioStream): Boolean =
        EPISODE_PATTERN.containsMatchIn(perFileLine(stream)) ||
            EPISODE_PATTERN.containsMatchIn(stream.behaviorHints?.filename.orEmpty())

    /**
     * One row per (season, episode), keeping the best available release
     * (resolution first, then seeders). Multi-file season packs are expanded
     * through their per-file names.
     */
    private fun buildEpisodes(
        streams: List<TorrentioStream>,
        meta: Meta
    ): List<Episode> {
        data class Candidate(val stream: TorrentioStream, val rank: Long)

        val best = HashMap<String, Candidate>()
        val order = ArrayList<String>()
        for (s in streams) {
            if (s.infoHash.isNullOrBlank()) continue
            val source = episodeSourceLine(s) ?: continue
            val match = EPISODE_PATTERN.find(source) ?: continue
            val season = match.groupValues[1].toInt()
            val episode = match.groupValues[2].toInt()
            val key = "$season:$episode"
            val rank = qualityValue(qualityLabel(s)).toLong() * 100_000 + seeders(s)
            val current = best[key]
            if (current == null || rank > current.rank) {
                if (current == null) order.add(key)
                best[key] = Candidate(s, rank)
            }
        }

        return order.mapNotNull { key ->
            val (seasonNum, episodeNum) = key.split(":").map { it.toInt() }
            val candidate = best[key] ?: return@mapNotNull null
            val s = candidate.stream
            val perFile = perFileLine(s)
            val raw = if (EPISODE_PATTERN.containsMatchIn(perFile)) perFile else
                s.behaviorHints?.filename.orEmpty()
            val details = listOfNotNull(
                qualityLabel(s).takeIf { it.isNotBlank() },
                sizeOf(s).takeIf { it.isNotBlank() },
                seeders(s).takeIf { it > 0 }?.toString()?.let { "$it seeders" },
                sourceOf(s).takeIf { it.isNotBlank() }
            ).joinToString(" • ")
            newEpisode(episodeData(s, seasonNum, episodeNum), {
                name = cleanEpisodeName(raw, meta.name)
                season = seasonNum
                episode = episodeNum
                posterUrl = meta.poster
                description = details
            }, fix = false)
        }
            .sortedWith(compareBy({ it.season ?: 0 }, { it.episode ?: 0 }))
            .take(MAX_EPISODES)
    }

    /** A null fileIdx stays empty so no cs_file=0 is sent; the app then uses the
     * season and episode hint instead of wrongly taking file 0. */
    private fun episodeData(s: TorrentioStream, season: Int, episode: Int): String = listOf(
        s.infoHash.orEmpty(),
        s.fileIdx?.toString().orEmpty(),
        qualityLabel(s),
        sizeOf(s),
        seeders(s).toString(),
        sourceOf(s),
        season.toString(),
        episode.toString()
    ).joinToString("|")

    /** One extractor entry for a (stream, quality, debrid) triple. */
    private suspend fun magnetLink(
        s: TorrentioStream,
        label: String,
        debrid: String
    ): ExtractorLink {
        val details = listOfNotNull(
            label.takeIf { it.isNotBlank() },
            sizeOf(s).takeIf { it.isNotBlank() },
            seeders(s).takeIf { it > 0 }?.toString()?.let { "$it seeders" },
            sourceOf(s).takeIf { it.isNotBlank() }
        ).joinToString(" • ")
        return newExtractorLink(
            source = name,
            name = "• $debrid • ${details.ifBlank { "Torrent stream" }}",
            url = magnet(s.infoHash.orEmpty(), s.fileIdx, debrid),
            type = ExtractorLinkType.MAGNET
        ) {
            quality = qualityValue(label)
        }
    }

    /**
     * Magnet with client-side hints:
     *  - cs_file=<idx>   file pick for multi-file releases (episode selection)
     *  - cs_debrid=<n>   which debrid the user chose (Torrin / TorBox)
     * Both are stripped by the debrid clients before submission.
     */
    private fun magnet(
        infoHash: String,
        fileIdx: Int?,
        debrid: String,
        season: Int? = null,
        episode: Int? = null,
    ): String =
        "magnet:?xt=urn:btih:$infoHash" +
            (fileIdx?.let { "&cs_file=$it" } ?: "") +
            (if (episode == null) "" else (season?.let { "&cs_season=$it" } ?: "") + "&cs_episode=$episode") +
            "&cs_debrid=$debrid"

    /** Second line of torrentio's `name` field: "4k DV | HDR10+", "1080p HEVC", ... */
    private fun qualityLabel(s: TorrentioStream): String {
        val label = s.name?.lineSequence()?.drop(1)?.firstOrNull()?.trim().orEmpty()
        if (label.isNotEmpty()) return label
        val file = s.behaviorHints?.filename.orEmpty()
        val match = RESOLUTION_PATTERN.find(file)
        return match?.groupValues?.get(1)?.lowercase() ?: ""
    }

    /** Map a quality label to a player resolution value (2160/1080/...). */
    private fun qualityValue(label: String): Int {
        if (label.contains("4k", ignoreCase = true) || label.contains("2160", ignoreCase = true)) {
            return 2160
        }
        val match = RESOLUTION_PATTERN.find(label)
        return match?.groupValues?.get(1)?.toIntOrNull() ?: 0
    }

    private fun seeders(s: TorrentioStream): Int =
        SEEDERS_PATTERN.find(s.title.orEmpty())?.groupValues?.get(1)?.toIntOrNull() ?: 0

    private fun sizeOf(s: TorrentioStream): String =
        SIZE_PATTERN.find(s.title.orEmpty())?.groupValues?.get(1).orEmpty()

    private fun sourceOf(s: TorrentioStream): String =
        SOURCE_PATTERN.find(s.title.orEmpty())?.groupValues?.get(1)?.trim().orEmpty()

    /** Per-file name inside a multi-line torrentio title, when present. */
    private fun perFileLine(s: TorrentioStream): String {
        val lines = s.title?.lineSequence()?.toList().orEmpty()
        return lines.getOrNull(1)?.trim().orEmpty()
    }

    /** The line an episode number should be parsed from. */
    private fun episodeSourceLine(s: TorrentioStream): String? {
        val perFile = perFileLine(s)
        if (EPISODE_PATTERN.containsMatchIn(perFile)) return perFile
        val file = s.behaviorHints?.filename
        if (!file.isNullOrBlank() && EPISODE_PATTERN.containsMatchIn(file)) return file
        return null
    }

    private fun cleanEpisodeName(raw: String, showName: String): String {
        var out = EXTENSION_PATTERN.replace(raw.trim(), "")
        if (showName.isNotBlank()) {
            out = out.replace(
                Regex("(?i)^${Regex.escape(showName)}\\s+"),
                ""
            )
        }
        return out.replace(WHITESPACE_PATTERN, " ").trim()
    }

    private fun encodePath(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private companion object {
        const val DATA_MOVIES = "trending-movies"
        const val DATA_TV = "trending-tv"
        const val DATA_LATEST_MOVIES = "trakt-latest-movies"
        const val DATA_LATEST_EPISODES = "trakt-latest-episodes"

        const val TRAKT_BASE = "https://api.trakt.tv"

        /**
         * The public Trakt API requires a registered client id in the
         * `trakt-api-key` header (403 Forbidden otherwise). The id is
         * configured by the user in Settings -> Player -> Metadata.
         */
        val traktClientId: String
            get() = traktApiKeyOverride ?: ""

        val TRAKT_HEADERS: Map<String, String>
            get() = mapOf(
                "User-Agent" to "TorrinTrakt/1.0 (CloudStream plugin)",
                "Content-Type" to "application/json",
                "trakt-api-version" to "2",
                "trakt-api-key" to traktClientId
            )

        const val MAX_ROW_SIZE = 24
        const val TYPE_TV = "TvSeries"

        const val IMDB_SUGGEST = "https://v2.sg.media-imdb.com/suggestion/%s/%s.json"
        const val TORRENTIO_STREAM = "https://torrentio.strem.fun/stream/%s/%s.json"

        // TMDB — metadata (plot/poster/year) source. Requires the user to
        // supply their own key in Settings -> Player -> Metadata. Without a
        // key all TMDB fetches return null and the plugin gracefully skips
        // metadata enrichment.
        val TMDB_API_KEY: String?
            get() = tmdbApiKeyOverride?.takeIf { it.isNotBlank() }
        const val TMDB_BASE = "https://api.themoviedb.org/3"
        const val TMDB_IMAGE_BASE = "https://image.tmdb.org/t/p/w500"

        const val MAX_SEARCH_RESULTS = 15
        const val MAX_MOVIE_LINKS = 12
        const val MAX_EPISODES = 500

        /** Debrid variants emitted per quality tier / episode. */
        val DEBRIDS = listOf("Torrin", "TorBox")

        val HEADERS = mapOf("User-Agent" to "Mozilla/5.0")

        val EPISODE_PATTERN = Regex("S(\\d{1,2})E(\\d{1,4})")
        val RESOLUTION_PATTERN = Regex("(\\d{3,4})p", RegexOption.IGNORE_CASE)
        val SEEDERS_PATTERN = Regex("👤\\s*(\\d+)")
        val SIZE_PATTERN = Regex("💾\\s*([\\d.,]+\\s*\\w+)")
        val SOURCE_PATTERN = Regex("⚙️?\\s*([^\\n|]+)$")
        val EXTENSION_PATTERN =
            Regex("\\.(mkv|mp4|avi|mov|m4v|webm|mpg|mpeg|ts|m2ts)$", RegexOption.IGNORE_CASE)
        val WHITESPACE_PATTERN = Regex("\\s+")
    }
}
