package top.egon.cola.platform.tianji.agent.application.port;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.lang.Nullable;
import top.egon.cola.component.tianshu.model.si.DdcSiDependencyManifestVO;
import top.egon.cola.component.tianshu.model.si.DdcSiDependencyManifestVO.VersionIdentityVO;

import java.util.List;
import java.util.Map;
import java.util.Set;

public interface TianshuTemplateResolverPort {
    ResolvedAgentExecutionBundle resolveBundle(long tenantId, String bizCode, String namespaceCode,
                                               String envCode, @Nullable String appCode, String agentKey,
                                               @Nullable Integer pinnedVersionNo);
    ResolvedAgentExecutionBundle resolveBundle(@Positive long tenantId, @NotBlank @Size(max = 256) String bizCode,
                                               @NotBlank @Size(max = 256) String namespaceCode, @NotBlank @Size(max = 256) String envCode,
                                               @Nullable @Size(max = 256) String ownerAppCode, @NotBlank @Size(max = 256) String callerAppCode,
                                               @NotBlank @Size(max = 256) String agentKey, @Positive long pinnedVersionNo);

    public record ResolvedAgentExecutionBundle(String agentKey, long versionNo, String digestSha256,
            String modelKey, @Nullable String systemInstruction, int maxSteps, int timeoutSeconds,
            List<ResolvedPrompt> prompts, List<ResolvedSkill> skills, List<ResolvedMcpServer> mcpServers,
            String bizCode, String namespaceCode, String envCode, @Nullable String ownerAppCode, String callerAppCode,
            DdcSiDependencyManifestVO dependencyManifest, List<ResolvedResourceVO> resources) {
        public ResolvedAgentExecutionBundle {
            prompts = List.copyOf(prompts); skills = List.copyOf(skills); mcpServers = List.copyOf(mcpServers);
            resources = List.copyOf(resources);
        }
        @Override public String toString() {
            return "ResolvedAgentExecutionBundle[version=" + versionNo + ", resources=" + resources.size()
                    + ", closureDigest=" + dependencyManifest.closureDigest() + "]";
        }
    }

    public record ResolvedResourceVO(VersionIdentityVO identity, String key, @Nullable String ownerAppCode, String specJson) {
        @Override public String toString() { return "ResolvedResourceVO[identity=" + identity + "]"; }
    }

    public record ResolvedPrompt(String resourceKey, long versionNo, String digestSha256, String content) {
        @Override public String toString() { return "ResolvedPrompt[version=" + versionNo + ", digest=" + digestSha256 + "]"; }
    }

    public record ResolvedSkill(String resourceKey, long versionNo, String digestSha256, @Nullable String markdown) {
        @Override public String toString() { return "ResolvedSkill[version=" + versionNo + ", digest=" + digestSha256 + "]"; }
    }

    public record ResolvedMcpServer(String resourceKey, long versionNo, String digestSha256,
            @Nullable String transport, @Nullable String endpoint, @Nullable String command, @Nullable String credentialRef,
            Set<String> headerNames) {
        public ResolvedMcpServer { headerNames = Set.copyOf(headerNames); }
        @Override public String toString() {
            return "ResolvedMcpServer[version=" + versionNo + ", digest=" + digestSha256 + "]";
        }
    }
}
