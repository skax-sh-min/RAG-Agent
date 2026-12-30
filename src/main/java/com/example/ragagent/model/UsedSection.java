package com.example.ragagent.model;

/**
 * 청크 안에서 답변이 쓴 절 하나({@code service.ChunkSections} 가 가린다).
 *
 * @param no    지금 번호
 * @param title 번호와 꾸밈 글자를 뺀 제목 — 원문 보기가 이 제목으로 자리를 찾는다
 */
public record UsedSection(String no, String title) {}
