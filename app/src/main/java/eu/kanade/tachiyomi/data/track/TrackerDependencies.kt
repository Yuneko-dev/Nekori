package eu.kanade.tachiyomi.data.track

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.domain.track.interactor.AddTracks
import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.serialization.json.Json
import tachiyomi.domain.track.interactor.InsertTrack

@Inject
@SingleIn(AppScope::class)
class TrackerDependencies(
    val context: Context,
    val trackPreferences: TrackPreferences,
    val networkService: NetworkHelper,
    val addTracksLazy: Lazy<AddTracks>,
    val insertTrack: InsertTrack,
    val json: Json,
)
