package vip.mate.wiki.dto;

import vip.mate.wiki.service.WikiRetrievalAccess;

public record WikiRetrievalRequest(WikiRetrievalAccess access, Long kbId, String query,
                                   String mode, int topK, long deadlineNanos) {}
