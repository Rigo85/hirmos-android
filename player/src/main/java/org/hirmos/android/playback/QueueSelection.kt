package org.hirmos.android.playback

import android.os.Bundle
import org.hirmos.android.online.QueueChoice
import org.hirmos.android.online.QueueBasis
import org.hirmos.android.online.PlaybackAnchor
import org.hirmos.android.online.RemoteTarget
import org.hirmos.android.online.Output
import org.hirmos.android.online.PlaybackTap
import org.hirmos.android.network.SongChoice
import org.hirmos.android.network.SongSection

internal fun RemoteTarget.toBundle() = Bundle().apply {
    putString("session", session)
    putString("current", anchor.item)
    putString("instance", anchor.instance)
    putLong("epoch", anchor.epoch)
    putInt("attempt", anchor.attempt)
}

internal fun Bundle.remoteTarget() = RemoteTarget(requireNotNull(getString("session")),
    PlaybackAnchor(getString("current"), getString("instance"), getLong("epoch", -1), getInt("attempt", -1)))

internal fun QueueBasis.toBundle(profile: String) = RemoteTarget(session, anchor).toBundle().apply {
    putString("profile", profile)
    putLong("queueRevision", revision)
    putString("status", status)
    putString("owner", owner)
}

internal fun Bundle.sameSelection(profile: String, basis: QueueBasis): Boolean =
    getString("profile") == profile && remoteTarget() == RemoteTarget(basis.session, basis.anchor) &&
        getLong("queueRevision", -1) == basis.revision && getString("status") == basis.status && getString("owner") == basis.owner

internal fun PlaybackTap.toBundle() = target.toBundle().apply {
    putString("profile", profile)
    putString("track", track)
    putString("status", status)
    putString("renderer", owner)
    putString("output", output.name)
    pausedAt?.let { putLong("pausedAt", it) }
    activeFailure?.let { putString("failure", it) }
    failureQueue?.let { putLong("failureQueue", it) }
    failureRepeat?.let { putString("failureRepeat", it) }
}

internal fun Bundle.playbackTap() = PlaybackTap(requireNotNull(getString("profile")), remoteTarget(),
    requireNotNull(getString("track")), requireNotNull(getString("status")), getString("renderer"),
    Output.valueOf(requireNotNull(getString("output"))), getLong("pausedAt").takeIf { containsKey("pausedAt") },
    getString("failure"), getLong("failureQueue").takeIf { containsKey("failureQueue") }, getString("failureRepeat"))

/** The controller passes only the tapped occurrence and its preconditions, never a queue or credentials. */
internal fun QueueChoice.toBundle() = Bundle().apply {
    putString("session", session)
    putLong("queueRevision", queueRevision)
    putString("current", current)
    putString("instance", instance)
    putLong("epoch", epoch)
    putInt("attempt", attempt)
    putString("status", status)
    putString("item", item)
}

internal fun Bundle.queueChoice() = QueueChoice(
    requireNotNull(getString("session")), getLong("queueRevision", -1),
    getString("current"), getString("instance"), getLong("epoch", -1), getInt("attempt", -1),
    requireNotNull(getString("status")), requireNotNull(getString("item")),
)

internal fun SongChoice.toBundle() = Bundle().apply {
    putLong("page", page)
    putString("section", section.name)
    putInt("index", index)
    putString("track", id)
    putInt("count", count)
}

internal fun Bundle.songChoice() = SongChoice(
    getLong("page", -1), SongSection.valueOf(requireNotNull(getString("section"))),
    getInt("index", -1), requireNotNull(getString("track")), getInt("count", -1),
)
