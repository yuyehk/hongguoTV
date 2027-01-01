// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.os.Handler
import com.hongguotv.core.ContentRepository
import com.hongguotv.core.Detail
import com.hongguotv.core.RequestScope
import com.hongguotv.core.ResumePlayback
import com.hongguotv.core.SeasonOption
import com.hongguotv.core.Series
import java.io.IOException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future

/** The dialog owns its requests. Browsing a season never takes over the player's active request. */
internal class EpisodeSeasonPicker(
    private val origin: Detail,
    private val index: Int,
    private val repository: ContentRepository,
    private val library: Library,
    private val worker: ExecutorService,
    private val main: Handler,
    private val alive: () -> Boolean,
    private val failed: () -> Unit,
) {
    var preview = origin
        private set
    var options = emptyList<SeasonOption>()
        private set
    private val loaded = linkedMapOf<String, Detail>()
    private lateinit var panel: EpisodePanel
    private var scope: RequestScope? = null
    private var job: Future<*>? = null

    fun attach(view: EpisodePanel, catalog: List<Series>) {
        panel = view
        fun display(rows: List<SeasonOption>) {
            if (rows.size < 2) return
            options = rows
            panel.seasons(rows, origin.series.id, ::choose)
        }
        display(repository.cachedSeasons(origin.series, catalog))
        panel.show()
        if (repository.needsSeasonLookup(origin.series)) {
            request({ repository.loadSeasons(origin.series, catalog) }, ::display) {
                // The original season and any locally known siblings remain selectable.
            }
        }
    }

    private fun choose(series: Series) {
        close()
        val cached = if (series.id == origin.series.id) origin else loaded[series.id]
        if (cached != null) {
            show(cached)
            return
        }
        panel.loading(series.id)
        request({
            repository.detail(series).also {
                if (it.series.id != series.id || it.episodes.isEmpty()) throw IOException()
            }
        }, { data ->
            if (loaded.size >= 4) loaded.remove(loaded.keys.first())
            loaded[series.id] = data
            show(data)
        }, {
            panel.loading(null)
            failed()
        })
    }

    private fun show(data: Detail) {
        preview = data
        val progress = library.progress(data.series.id)
        val playing = if (data === origin) index else -1
        val target = if (playing >= 0) playing else ResumePlayback.target(
            data.episodes, progress?.episodeId, progress?.position ?: 0, progress?.completed == true,
        ).index
        val watched = progress?.let { data.episodes.indexOf(it.episodeId).takeIf { i -> i >= 0 } }
        panel.episodes(data.series.id, data.episodes.size, playing, target, watched, progress?.completed == true)
    }

    private fun <T> request(fetch: () -> T, done: (T) -> Unit, failure: () -> Unit) {
        val owner = RequestScope()
        scope = owner
        job = worker.submit {
            val value = try { Result.success(owner.run(fetch)) }
                catch (error: Exception) { Result.failure(error) }
            main.post {
                if (scope !== owner || !panel.showing || !alive()) return@post
                scope = null
                job = null
                value.fold(done) { failure() }
            }
        }
    }

    fun close() {
        scope?.cancel()
        scope = null
        job?.cancel(true)
        job = null
    }
}
