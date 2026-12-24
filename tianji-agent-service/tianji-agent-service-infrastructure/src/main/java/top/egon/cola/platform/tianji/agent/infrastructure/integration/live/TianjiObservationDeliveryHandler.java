package top.egon.cola.platform.tianji.agent.infrastructure.integration.live;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import top.egon.cola.component.outbox.delivery.DeliveryContext;
import top.egon.cola.component.outbox.delivery.DeliveryHandler;
import top.egon.cola.component.outbox.delivery.DeliveryResult;
import top.egon.cola.platform.tianquan.auth.starter.TianquanClientCredentialsClient;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

/** Destination, scope and audience are controlled by the deployment, never by model arguments. */
@Slf4j
@RequiredArgsConstructor(onConstructor_ = @Autowired)
public final class TianjiObservationDeliveryHandler implements DeliveryHandler {
    private final TianquanClientCredentialsClient identity;
    private final URI endpoint;
    private final HttpClient client = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(2)).build();

    @Override public String channel() { return TianjiOutboxObservationWriter.CHANNEL; }

    @Override
    public void validateDestination(String destination) {
        if (!TianjiOutboxObservationWriter.DESTINATION.equals(destination)) {
            throw new IllegalArgumentException("Unknown Agent observation destination");
        }
    }

    @Override
    public DeliveryResult deliver(DeliveryContext context) throws InterruptedException {
        validateDestination(context.destination());
        String tenant = context.headers().get("tenantId");
        if (tenant == null || !tenant.matches("[1-9][0-9]{0,18}") || !"1".equals(context.schemaVersion())) {
            return DeliveryResult.permanentFailure("INVALID_EVENT", "Missing tenant or unsupported schema");
        }
        try {
            var headers = identity.buildOutboundHeaders("tianxuan", List.of("tianxuan:agent:ingest"),
                    Long.parseLong(tenant), null, null);
            var remaining = Duration.between(Instant.now(), context.deadline());
            if (!remaining.isPositive()) return DeliveryResult.retryableFailure("DEADLINE", "Delivery deadline exceeded");
            var request = HttpRequest.newBuilder(endpoint)
                    .timeout(remaining.compareTo(Duration.ofSeconds(6)) > 0 ? Duration.ofSeconds(6) : remaining)
                    .header("Content-Type", "application/json")
                    .header("Idempotency-Key", context.messageId())
                    .POST(HttpRequest.BodyPublishers.ofString(context.payload()));
            headers.forEach(request::header);
            int status = client.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
            if (status >= 200 && status < 300) return DeliveryResult.success();
            String code = "TIANXUAN_HTTP_" + status;
            if (status == 408 || status == 429 || status >= 500) {
                return DeliveryResult.retryableFailure(code, "Agent observation receiver unavailable");
            }
            log.warn("Observation delivery rejected eventId={} httpStatus={}", context.messageId(), status);
            return DeliveryResult.permanentFailure(code, "Agent observation rejected");
        } catch (IOException | RuntimeException failure) {
            log.warn("Observation transport unavailable eventId={} cause={}", context.messageId(),
                    failure.getClass().getSimpleName());
            return DeliveryResult.retryableFailure("DELIVERY_UNAVAILABLE", "Observation transport unavailable");
        }
    }
}
