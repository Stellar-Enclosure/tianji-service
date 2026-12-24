package top.egon.cola.platform.tianji.agent.infrastructure.integration.live;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.ExpectedCount.manyTimes;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/** A tenant may see a platform publication but cannot load a platform version from its own version endpoint. */
public class TianshuPublishedAgentTest {
    private static final String KEY = "portal-general-assistant";
    private static final String RESOURCE = "127701586425233408";
    private static final String VERSION = "127701586425233411";
    private final ObjectMapper mapper = new ObjectMapper();
    private final AtomicInteger versionReads = new AtomicInteger();
    private final TianjiIntegratedRuntimeProperties properties = new TianjiIntegratedRuntimeProperties();
    private final ObjectNode item = mapper.createObjectNode().put("id", RESOURCE).put("resourceKey", KEY)
            .put("kind", "AGENT").put("lifecycleStatus", "PUBLISHED").put("envCode", "test")
            .put("visibilityScope", "PLATFORM").put("origin", "PLATFORM_GITOPS")
            .put("currentVersionNo", 2).put("currentVersionId", VERSION).put("lastVersionNo", 3)
            .put("contentSha256", "a".repeat(64)).put("specJson", spec("WORKSPACE", "draft-model"));
    private final ObjectNode published = item.putObject("publishedVersion")
            .put("id", VERSION).put("resourceId", RESOURCE).put("versionNo", 2).put("kind", "AGENT")
            .put("digestSha256", "b".repeat(64)).put("specJson", spec(null, "published-model"));

    @Test
    public void visiblePlatformVersionDrivesThePortalWorkspaceWithoutTenantVersionReads() {
        var client = client();
        var bundle = client.resolveAgentBundle(101L, KEY, 2L).orElseThrow();
        assertThat(bundle.sandbox().workspace(properties, KEY, "chat-one", 0)).isTrue();
        assertThat(bundle.sandbox().workspace(properties, KEY, "chat-one", 1)).isFalse();
        assertThat(bundle.agent().modelKey()).isEqualTo("published-model");
        assertThat(bundle.agent().contentSha256()).isEqualTo("b".repeat(64));
        assertThat(bundle.agent().version()).isEqualTo(2L);
        assertThat(client.listPublishedAgents(101L)).containsExactly(bundle.agent());
        assertThat(versionReads.get()).isZero();
    }

    @Test
    public void editingTheDraftCannotOverrideAnExplicitPublishedDenial() {
        published.put("specJson", spec("DISABLED", "locked-model"));
        var bundle = client().resolveAgentBundle(101L, KEY, null).orElseThrow();
        assertThat(bundle.agent().modelKey()).isEqualTo("locked-model");
        assertThat(bundle.sandbox().scripts(properties)).isFalse();
        assertThat(bundle.sandbox().workspace(properties, KEY, "chat-one", 0)).isFalse();
        assertThat(versionReads.get()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"resourceId", "id", "versionNo", "kind", "lifecycle", "digest", "absent", "malformed"})
    public void rejectsMissingOrInconsistentSnapshotsWithoutUsingTheEditableDraft(String field) {
        switch (field) {
            case "lifecycle" -> item.put("lifecycleStatus", "DRAFT");
            case "digest" -> published.put("digestSha256", "");
            case "absent" -> item.remove("publishedVersion");
            case "malformed" -> published.put("specJson", "{broken");
            case "versionNo" -> published.put(field, 3);
            default -> published.put(field, "different");
        }
        assertThat(client().resolveAgentBundle(101L, KEY, null)).isEmpty();
        assertThat(versionReads.get()).isZero();
    }

    @Test
    public void explicitPinsNeverSilentlyUseTheCurrentPublication() {
        assertThat(client().resolveAgentBundle(101L, KEY, 1L)).isEmpty();
        assertThat(versionReads.get()).isZero();
        item.put("visibilityScope", "TENANT").put("origin", "CONSOLE");
        var prior = client().resolveAgentBundle(101L, KEY, 1L).orElseThrow();
        assertThat(prior.agent().version()).isEqualTo(1L);
        assertThat(prior.agent().modelKey()).isEqualTo("archived-model");
        assertThat(prior.sandbox().workspace(properties, KEY, "chat-one", 0)).isFalse();
        assertThat(prior.sandbox().scripts(properties)).isTrue();
        assertThat(versionReads.get()).isOne();
    }

    @Test
    public void olderTenantCatalogReadsTheExactVersionOnce() {
        item.put("visibilityScope", "TENANT").put("origin", "CONSOLE").remove("publishedVersion");
        var bundle = client().resolveAgentBundle(101L, KEY, null).orElseThrow();
        assertThat(bundle.agent().modelKey()).isEqualTo("published-model");
        assertThat(bundle.sandbox().workspace(properties, KEY, "chat-one", 0)).isTrue();
        assertThat(versionReads.get()).isOne();
    }

    @ParameterizedTest
    @ValueSource(ints = {200, 401, 403, 503})
    public void anEmptyOrUnavailableVisibilityResultNeverTriggersAnUnscopedCatalogRead(int status) {
        properties.setTianshuBaseUrl("http://catalog.invalid");
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        server.expect(request -> assertThat(request.getURI().getPath()).endsWith("/resources/visible"))
                .andRespond(withStatus(HttpStatus.valueOf(status)).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"code\":10000,\"data\":[]}"));
        var catalog = new TianshuSiCatalogHttpClient(builder.build(), null, properties, mapper);
        assertThat(catalog.resolveAgentBundle(101L, KEY, null)).isEmpty();
        server.verify();
    }

    @Test
    public void legacyTenantVersionMustMatchTheVersionIdentifierFromTheCatalog() {
        item.put("visibilityScope", "TENANT").put("origin", "CONSOLE").remove("publishedVersion");
        published.put("id", "22");
        assertThat(client().resolveAgentBundle(101L, KEY, null)).isEmpty();
    }

    private String spec(String mode, String model) {
        var definition = mapper.createObjectNode().put("modelKey", model).put("systemInstruction", "Use verified files");
        if (mode != null) definition.putObject("sandbox").put("mode", mode);
        return definition.toString();
    }

    private TianshuSiCatalogHttpClient client() {
        properties.setCodingEnabled(true);
        properties.setTianshuBaseUrl("http://catalog.invalid");
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        server.expect(manyTimes(), request -> assertThat(request.getHeaders().getFirst("X-Egon-Tianshu-Tenant"))
                .isEqualTo("101")).andRespond(request -> {
            var uri = request.getURI();
            if (uri.getPath().contains("/versions/")) {
                versionReads.incrementAndGet();
                if ("PLATFORM".equals(item.path("visibilityScope").asText())) {
                    return withStatus(HttpStatus.NOT_FOUND).createResponse(request);
                }
                var snapshot = published.deepCopy();
                if (uri.getPath().endsWith("/1")) {
                    snapshot.put("id", "110").put("versionNo", 1)
                            .put("specJson", spec("SCRIPT", "archived-model"));
                }
                var response = mapper.createObjectNode().put("code", 10000).set("data", snapshot);
                return withSuccess(response.toString(), MediaType.APPLICATION_JSON).createResponse(request);
            }
            if (uri.getPath().endsWith("/visible") && uri.getQuery().contains("kind=AGENT")) {
                var result = mapper.createObjectNode().put("code", 10000);
                result.putArray("data").add(item);
                return withSuccess(result.toString(), MediaType.APPLICATION_JSON).createResponse(request);
            }
            return withSuccess("{\"data\":[],\"records\":[]}", MediaType.APPLICATION_JSON).createResponse(request);
        });
        return new TianshuSiCatalogHttpClient(builder.build(), null, properties, mapper);
    }
}
