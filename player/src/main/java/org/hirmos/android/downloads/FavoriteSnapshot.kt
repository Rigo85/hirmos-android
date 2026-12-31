package org.hirmos.android.downloads

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.hirmos.android.network.AccessRecord
import org.hirmos.android.network.OnlineFailure
import org.hirmos.android.network.OnlineGateway
import org.hirmos.android.network.RemoteTrack

/** One membership read. Never derive a download from the screen's moving, paginated list. */
internal suspend fun OnlineGateway.favoritePlan(access: AccessRecord, current: () -> Boolean): SavePlan? {
    suspend fun checkAccount() {
        currentCoroutineContext().ensureActive()
        if (!current() || access.session.expiresAt <= System.currentTimeMillis())
            throw OnlineFailure(OnlineFailure.Kind.SESSION)
    }
    checkAccount()
    val ids = favoriteReferences(access)
    checkAccount()
    if (ids.isEmpty()) return null
    if (ids.size > 5000) throw OnlineFailure(OnlineFailure.Kind.FAVORITES_LIMIT)
    if (ids.toSet().size != ids.size || !ids.all(referencePattern::matches))
        throw OnlineFailure(OnlineFailure.Kind.RESPONSE)
    val songs = ArrayList<RemoteTrack>(ids.size)
    for (batch in ids.chunked(50)) {
        checkAccount()
        val result = lookup(access, batch)
        checkAccount()
        if (result.missing.isNotEmpty() || result.found.size != batch.size)
            throw OnlineFailure(OnlineFailure.Kind.UNAVAILABLE, result.retryAfterMs)
        for (id in batch) {
            val track = result.found[id]
            if (track == null || track.id != id) throw OnlineFailure(OnlineFailure.Kind.RESPONSE)
            songs.add(track)
        }
    }
    return SavePlan(SavePlan.FAVORITES, "Favoritos", "Copia de Favoritos", songs)
}
