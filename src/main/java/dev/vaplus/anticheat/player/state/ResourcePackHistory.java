package dev.vaplus.anticheat.player.state;

import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientResourcePackStatus.Result;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/** Offer IDs observed from login through configuration and play. Owner thread only. */
public final class ResourcePackHistory {

    static final int MAX_OFFERS = 64;
    private static final long OFFER_WINDOW_NANOS = 5_000_000_000L;

    private final Set<UUID> offered = new HashSet<>();
    private boolean complete = true;
    private UUID pendingPlayOffer;
    private long playOfferAt;
    private boolean accepted;
    private boolean reported;

    public void invalidate() {
        complete = false;
        offered.clear();
        pendingPlayOffer = null;
        accepted = false;
    }

    public void offer(UUID id, boolean inPlay, long now) {
        if (!complete) {
            return;
        }
        if (id == null || (offered.add(id) && offered.size() > MAX_OFFERS)) {
            invalidate();
            return;
        }
        // Retain popped/superseded IDs too: their asynchronous status replies may still arrive.
        pendingPlayOffer = inPlay ? id : null;
        playOfferAt = now;
        accepted = false;
    }

    /** True once per connection for the wrong-ID accept/load pair after a recent unanswered play offer. */
    public boolean onStatus(UUID playerId, UUID packId, Result status, long now) {
        if (!complete || pendingPlayOffer == null || reported) {
            return false;
        }
        if (now - playOfferAt > OFFER_WINDOW_NANOS || pendingPlayOffer.equals(packId)) {
            pendingPlayOffer = null;
            accepted = false;
            return false;
        }
        if (!playerId.equals(packId) || offered.contains(packId)) {
            return false;
        }
        if (status == Result.ACCEPTED) {
            accepted = true;
            return false;
        }
        boolean matched = status == Result.SUCCESSFULLY_LOADED && accepted;
        accepted = false;
        reported = matched;
        return matched;
    }
}
