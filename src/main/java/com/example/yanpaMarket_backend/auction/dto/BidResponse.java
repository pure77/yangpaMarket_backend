package com.example.yanpaMarket_backend.auction.dto;

import java.time.LocalDateTime;

/**
 * 입찰 성공 REST 응답.
 * [version] = Auction.version(커밋된 값). 프론트가 오래된 데이터를 버리는 기준(spec 5-1).
 */
public record BidResponse(
        String bidId,
        long price,
        long currentHighestPrice,
        int bidCount,
        LocalDateTime createdAt,
        int version
) {
    public static BidResponse of(
            String bidPublicId, long price, long currentHighestPrice, int bidCount, LocalDateTime createdAt,
            int version) {
        return new BidResponse(bidPublicId, price, currentHighestPrice, bidCount, createdAt, version);
    }
}
