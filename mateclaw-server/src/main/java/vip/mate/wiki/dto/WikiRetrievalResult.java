package vip.mate.wiki.dto;

import java.util.List;

public record WikiRetrievalResult(List<Page> pages, String status, String effectiveMode,
                                  boolean semanticApplied, List<String> degradedReasons, boolean truncated) {
    public record Page(String kbId, String slug, String title, String summary, String snippet,
                       List<String> matchedBy, String reason, double score, List<ImageRef> imageRefs) {}
}
