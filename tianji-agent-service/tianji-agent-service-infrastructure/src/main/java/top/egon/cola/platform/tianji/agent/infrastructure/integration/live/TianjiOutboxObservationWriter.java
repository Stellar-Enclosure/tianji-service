package top.egon.cola.platform.tianji.agent.infrastructure.integration.live;

import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.transaction.support.TransactionTemplate;
import top.egon.cola.component.outbox.api.OutboxMessage;
import top.egon.cola.component.outbox.api.TenantScopedOutboxKey;
import top.egon.cola.component.outbox.api.TransactionalOutbox;

import java.util.Map;
import java.util.function.Consumer;

/** One durable write per boundary. Existing receipt transactions are joined, never held during transport. */
@Slf4j
public record TianjiOutboxObservationWriter(TransactionalOutbox outbox, TransactionTemplate transactions)
        implements Consumer<ObjectNode> {
    public static final String CHANNEL = "tianji-agent-observation";
    public static final String DESTINATION = "tianxuan-agent-events";

    @Override
    public void accept(ObjectNode event) {
        String id = event.path("eventId").asText();
        long tenantId = Long.parseLong(event.path("tenantId").asText());
        var key = TenantScopedOutboxKey.of(tenantId, "agent-observation", id);
        var message = OutboxMessage.builder()
                .messageId(id).idempotencyKey(key)
                .channel(CHANNEL).destination(DESTINATION).schemaVersion("1")
                .headers(Map.of("tenantId", Long.toString(tenantId)))
                .traceId(event.path("traceId").asText(null)).payload(event.toString()).build();
        transactions.executeWithoutResult(status -> {
            var receipt = outbox.enqueue(message);
            if (receipt == null || !id.equals(receipt.messageId()) || !key.equals(receipt.idempotencyKey())) {
                throw new IllegalStateException("TIANJI_OBSERVATION_RECEIPT_MISMATCH");
            }
        });
    }
}
