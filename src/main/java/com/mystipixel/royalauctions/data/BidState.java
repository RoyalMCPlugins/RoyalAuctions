package com.mystipixel.royalauctions.data;

import java.util.UUID;

/** The part of a listing that changes while it is up: its bids, end time and status. */
public record BidState(ListingStatus status, double currentBid, UUID topBidderId, String topBidderName, int bidCount,
                       long expiresAt, UUID bidderProfile) {
}
