package io.github.qhung13.asep.codedelivery;

import java.net.URI;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Map;
import java.util.UUID;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.security.oauth2.jwt.Jwt;

/** Values are set by the trusted deployer. One enrolled run and operation. */
@ConfigurationProperties("asep.workflow-dashboard")
record WorkflowDashboardSettings(UUID runId, UUID operationId, String ownerSubject, String audience,
        URI issuer, URI jwks, Path gitlabReadFile, Path databasePasswordFile, Path databaseCaFile, String databaseUrl) {
    WorkflowDashboardSettings {
        if (runId == null || operationId == null || ownerSubject == null || ownerSubject.isBlank()
                || audience == null || audience.isBlank() || !https(issuer) || !https(jwks)
                || !issuer.getRawAuthority().equals(jwks.getRawAuthority())
                || !absolute(gitlabReadFile) || !absolute(databasePasswordFile) || !absolute(databaseCaFile)
                || databaseUrl == null || !databaseUrl.matches("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]{1,5}/[a-z][a-z0-9_]{0,62}")) {
            throw new IllegalArgumentException("Workflow dashboard scope unavailable");
        }
    }

    boolean owner(Jwt identity) {
        if (identity == null || !ownerSubject.equals(identity.getSubject())) return false;
        Object access = identity.getClaims().get("resource_access");
        return access instanceof Map<?, ?> clients && clients.get(audience) instanceof Map<?, ?> client
                && client.get("roles") instanceof Collection<?> roles && roles.contains("owner");
    }

    private static boolean https(URI uri) {
        return uri != null && "https".equals(uri.getScheme()) && uri.getHost() != null
                && uri.getRawUserInfo() == null && uri.getRawQuery() == null && uri.getRawFragment() == null;
    }

    private static boolean absolute(Path path) {
        return path != null && path.isAbsolute() && path.normalize().equals(path);
    }
}
