package com.example.yanpaMarket_backend.auction.dto;

import java.time.LocalDateTime;

/**
 * WS broadcast: 입찰 갱신. remainingTime은 종료까지 남은 초.
 * [version] = Auction.version(커밋된 값). 프론트가 오래된 데이터를 버리는 기준(spec 5-1).
 * [bidId/bidCreatedAt] 방금 커밋된 입찰의 publicId·생성 시각. 프론트가 입찰 내역에 바로 끼워 넣는 용도다.
 */
public record BidUpdateMessage(
        String type,
        long currentPrice,
        int bidCount,
        long remainingTime,
        String maskedBidder,
        int version,
        String bidId,
        LocalDateTime bidCreatedAt
) {
    public static BidUpdateMessage of(long currentPrice, int bidCount, long remainingTime, String maskedBidder,
                                      int version, String bidId, LocalDateTime bidCreatedAt) {
        return new BidUpdateMessage(
                "BID_UPDATE", currentPrice, bidCount, remainingTime, maskedBidder, version, bidId, bidCreatedAt);
    }
}
