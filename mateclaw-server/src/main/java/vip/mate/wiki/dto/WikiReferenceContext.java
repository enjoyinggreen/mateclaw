package vip.mate.wiki.dto;

public record WikiReferenceContext(String text, WikiRetrievalResult retrieval, boolean truncated) {}
