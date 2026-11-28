// SPDX-License-Identifier: MPL-2.0
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.
package io.github.saltreactor.host

import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint
import com.xuncorp.spw.workshop.api.PluginPermissionDeniedException
import com.xuncorp.spw.workshop.api.WorkshopApi
import org.pf4j.Extension

internal data class Track(val id: String, val path: String, val durationMs: Long)

internal enum class TrackAccess { Available, PermissionDenied, Failed }

internal data class PlaybackFrame(
    val track: Track?,
    val positionMs: Long,
    val playing: Boolean,
    val revision: Long,
    val trackAccess: TrackAccess = TrackAccess.Available
)

/** Host positions arrive about once a second. Interpolate only while playing. */
internal class PlaybackClock(private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private var track: Track? = null
    private var positionMs = 0L
    private var measuredAt = nowMs()
    private var playing: Boolean? = null
    private var ready = true
    private var lastReported: Long? = null
    private var revision = 0L
    private var trackAccess = TrackAccess.Available

    fun readCurrentTrack(read: () -> Track? = ::currentTrack, action: PlaybackClock.(Track?) -> Unit) {
        val current = try {
            read()
        } catch (_: PluginPermissionDeniedException) {
            markTrackUnavailable(TrackAccess.PermissionDenied)
            return
        } catch (_: Exception) {
            markTrackUnavailable(TrackAccess.Failed)
            return
        }
        synchronized(this) {
            trackAccess = TrackAccess.Available
            action(current)
        }
    }

    @Synchronized
    private fun markTrackUnavailable(access: TrackAccess) {
        trackAccess = access
        updateTrack(null)
    }

    @Synchronized
    fun updateTrack(next: Track?) {
        if (track == next) return
        track = next
        anchor(0)
        lastReported = null
        revision++
    }

    @Synchronized
    fun position(next: Track?, ms: Long) {
        updateTrack(next)
        // A plugin enabled mid-song might not receive a play/pause event until the next click.
        if (playing == null && lastReported?.let { ms > it } == true) playing = true
        if (lastReported != null && (ms < positionMs || ms > estimate() + 1500)) revision++
        lastReported = ms
        anchor(ms)
    }

    @Synchronized
    fun seek(next: Track?, ms: Long) {
        updateTrack(next)
        lastReported = null
        anchor(ms)
        revision++
    }

    @Synchronized
    fun playing(next: Track?, enabled: Boolean) {
        updateTrack(next)
        anchor(estimate())
        playing = enabled
    }

    @Synchronized
    fun state(next: Track?, state: PlaybackExtensionPoint.State) {
        updateTrack(next)
        anchor(estimate())
        ready = state == PlaybackExtensionPoint.State.Ready
        if (state == PlaybackExtensionPoint.State.Idle) {
            anchor(0)
            lastReported = null
            revision++
        }
    }

    @Synchronized
    fun snapshot(): PlaybackFrame = PlaybackFrame(track, estimate(), track != null && ready && playing == true, revision, trackAccess)

    private fun anchor(ms: Long) {
        positionMs = ms.coerceAtLeast(0)
        measuredAt = nowMs()
    }

    private fun estimate(): Long {
        val elapsed = if (ready && playing == true) (nowMs() - measuredAt).coerceIn(0, 1250) else 0
        val duration = track?.durationMs?.takeIf { it > 0 } ?: Long.MAX_VALUE
        return (positionMs + elapsed).coerceAtMost(duration)
    }
}

internal fun currentTrack(): Track? = WorkshopApi.playback.getCurrentMediaItem()?.let {
    Track(it.id, it.path, it.duration)
}

@Extension
class ReactorPlayback : PlaybackExtensionPoint {
    override fun onStateChanged(state: PlaybackExtensionPoint.State) = dispatch { state(it, state) }
    override fun onIsPlayingChanged(isPlaying: Boolean) = dispatch { playing(it, isPlaying) }
    override fun onPositionUpdated(position: Long) = dispatch { position(it, position) }
    override fun onSeekTo(position: Long) = dispatch { seek(it, position) }

    override fun onLyricsLinesUpdated(lyricsLines: List<PlaybackExtensionPoint.LyricsLine>) =
        dispatch { updateTrack(it) }

    private fun dispatch(action: PlaybackClock.(Track?) -> Unit) {
        SaltReactorPlugin.playbackClock?.readCurrentTrack(action = action)
    }
}
