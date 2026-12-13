package com.example.yanpaMarket_backend.auction.realtime;

/** 중계 카운터 스냅샷: 발행 성공 / 대기열 초과로 버림 / 발행 실패 / 다른 서버에서 받아 전달. */
public record BroadcastStats(long published, long dropped, long publishFailures, long relayed) {
}
