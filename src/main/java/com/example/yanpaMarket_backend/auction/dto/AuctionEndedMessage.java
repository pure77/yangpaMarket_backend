package com.example.yanpaMarket_backend.auction.dto;

/**
 * WS broadcast: 경매 종료. winnerId는 낙찰자 publicId (입찰 없으면 null).
 * [version] = Auction.version(커밋된 값). 프론트가 오래된 데이터를 버리는 기준(spec 5-1).
 */
public record AuctionEndedMessage(String type, long finalPrice, String winnerId, int version) {

    public static AuctionEndedMessage of(long finalPrice, String winnerId, int version) {
        return new AuctionEndedMessage("AUCTION_ENDED", finalPrice, winnerId, version);
    }
}
