package vip.mate.wiki.service;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;

public final class WikiEmbeddingIdentity {
    private WikiEmbeddingIdentity() {}

    public static String of(String providerId, String endpoint, String modelName,
                            Integer requestedDimensions, String inputVersion, String family) {
        Objects.requireNonNull(providerId);
        Objects.requireNonNull(modelName);
        Objects.requireNonNull(inputVersion);
        if (requestedDimensions != null && requestedDimensions <= 0) {
            throw new IllegalArgumentException("Invalid embedding dimensions");
        }
        String policy = family == null ? "generic" : family;
        if (!policy.equals("generic") && !policy.equals("qwen3")) {
            throw new IllegalArgumentException("Invalid embedding family");
        }
        String[] parts = {providerId, normalizeEndpoint(endpoint), modelName,
                requestedDimensions == null ? "default" : requestedDimensions.toString(), inputVersion, policy};
        StringBuilder canonical = new StringBuilder();
        for (String part : parts) canonical.append(part.length()).append(':').append(part);
        return sourceHash(canonical.toString());
    }

    public static String normalizeEndpoint(String endpoint) {
        URI uri;
        try {
            uri = URI.create(Objects.requireNonNull(endpoint).trim()).normalize();
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("Invalid embedding endpoint");
        }
        if (uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null
                || uri.getRawFragment() != null || (!"http".equalsIgnoreCase(uri.getScheme())
                && !"https".equalsIgnoreCase(uri.getScheme()))) {
            throw new IllegalArgumentException("Invalid embedding endpoint");
        }
        String path = uri.getRawPath();
        while (path.endsWith("/")) path = path.substring(0, path.length() - 1);
        int port = uri.getPort();
        if ((port == 80 && "http".equalsIgnoreCase(uri.getScheme()))
                || (port == 443 && "https".equalsIgnoreCase(uri.getScheme()))) port = -1;
        return uri.getScheme().toLowerCase(java.util.Locale.ROOT) + "://"
                + uri.getHost().toLowerCase(java.util.Locale.ROOT)
                + (port == -1 ? "" : ":" + port) + path;
    }

    public static String sourceHash(String source) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(Objects.requireNonNull(source).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static boolean validVector(float[] vector) {
        if (vector == null || vector.length == 0) return false;
        double norm = 0;
        for (float value : vector) {
            if (!Float.isFinite(value)) return false;
            norm += (double) value * value;
        }
        return norm > 0 && Double.isFinite(norm);
    }

    public static boolean compatible(String queryIdentity, float[] query, String storedIdentity,
                                     Integer storedDimensions, float[] stored,
                                     String storedSourceHash, String currentSourceHash) {
        if (queryIdentity == null || !queryIdentity.matches("[0-9a-f]{64}")
                || !queryIdentity.equals(storedIdentity)) return false;
        if (!validVector(query) || !validVector(stored) || storedDimensions == null
                || storedDimensions != stored.length || query.length != stored.length) return false;
        return storedSourceHash != null && storedSourceHash.matches("[0-9a-f]{64}")
                && storedSourceHash.equals(currentSourceHash);
    }
}
