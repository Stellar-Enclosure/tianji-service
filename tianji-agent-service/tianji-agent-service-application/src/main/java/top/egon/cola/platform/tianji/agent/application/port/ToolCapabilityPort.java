package top.egon.cola.platform.tianji.agent.application.port;

import top.egon.cola.platform.tianji.agent.domain.tool.ToolDescriptor;
import top.egon.cola.platform.tianji.agent.domain.tool.ToolExecutionGrant;

import java.util.Optional;

public interface ToolCapabilityPort {
    Optional<ToolExecutionGrant.EvidenceVO> current(ToolExecutionGrant.BindingVO binding, ToolDescriptor descriptor);
}
