package top.egon.cola.platform.tianji.process.application.port;

import top.egon.cola.platform.tianji.process.domain.execution.ProcessNodeExecutionBO;

import java.time.Instant;
import java.util.List;

public interface ProcessNodeExecutionQueryPort {
    Instant now();
    List<ProcessNodeExecutionBO> list(long tenantId, String instanceId, String nodeId, Instant notAfter, NodePageKeyVO after, int limit);

    public record NodePageKeyVO(Instant startedAt, String occurrenceId, int attempt) {
        public NodePageKeyVO {
            if (startedAt == null || occurrenceId == null || attempt < 1 || attempt > 10) {
                throw new IllegalArgumentException("Invalid automation node page boundary");
            }
        }
    }
}
