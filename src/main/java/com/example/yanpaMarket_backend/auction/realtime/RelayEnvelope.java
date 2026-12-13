package com.example.yanpaMarket_backend.auction.realtime;

import tools.jackson.databind.JsonNode;

/**
 * [무엇] Redis 채널 auction:events로 오가는 메시지 봉투(spec 4-3).
 * [왜] origin = 보낸 서버 ID(자기 메시지 무시용), destination = STOMP 목적지, payload = 원래 메시지 JSON 그대로.
 *   payload를 JsonNode로 들고 있어야 다른 서버가 로컬 전송과 같은 필드·형태로 다시 내보낼 수 있다.
 */
public record RelayEnvelope(String origin, String destination, JsonNode payload) {
}
