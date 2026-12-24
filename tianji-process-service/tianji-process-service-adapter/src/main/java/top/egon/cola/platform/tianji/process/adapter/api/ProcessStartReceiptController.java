package top.egon.cola.platform.tianji.process.adapter.api;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import top.egon.cola.component.yuheng.openapi.annotation.EgonApiCatalog;
import top.egon.cola.component.yuheng.openapi.annotation.EgonGatewayPolicy;
import top.egon.cola.platform.tianji.contract.orchestration.GetProcessStartReceiptQuery;
import top.egon.cola.platform.tianji.contract.orchestration.ProcessStartReceiptDTO;
import top.egon.cola.platform.tianji.process.application.port.ProcessExecutionUseCase;
import top.egon.cola.platform.tianji.process.application.security.TianjiProcessAccess;
import top.egon.cola.platform.tianji.process.adapter.security.TianjiProcessPermissions;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScope;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.PermissionManifest;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.ResourceType;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.annotation.PermissionResource;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.annotation.RequiresPermissions;

import java.io.IOException;
import java.util.Set;

@Slf4j
@RestController("processStartReceiptController")
@RequestMapping(path = ProcessStartReceiptController.PATH, produces = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnProperty(prefix = "stellar.tianji.process.api",
        name = {"enabled", "start-receipt-read-enabled"}, havingValue = "true")
@Tag(name = "tianji-process")
@EgonApiCatalog(
        businessDomainCode = "xingyuan",
        businessDomainName = "平台治理域",
        entityDomainCode = "tianji-process",
        entityDomainName = "天机流程与案例编排实体域",
        interfaceGroupCode = "tianji-process")
@RequiredArgsConstructor(onConstructor_ = @Autowired)
@TianquanDataScope(menu = "tianji.page.processInstances", fallbackMenus = {"tianji.page.processCorrelations"})
public class ProcessStartReceiptController {
    public static final String PATH = "/api/tianji/v1/process-start-receipts";
    private static final Set<String> QUERY_PARAMETERS = Set.of("commandId", "requestSha256");

    @Qualifier("processExecutionService") private final ProcessExecutionUseCase processes;
    @Qualifier("tianjiProcessAccess") private final TianjiProcessAccess access;

    @Operation(operationId = "tianji.process.startReceipt.get", summary = "Get process start receipt")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = TianjiProcessPermissions.START_RECEIPT_GET_API, type = ResourceType.API,
            labelPage = "tianji.process.permissions", labelKey = "api.process.startReceipt",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER, PermissionManifest.PrincipalType.SERVICE},
            oauthScopes = TianjiProcessPermissions.READ_SCOPE)
    @RequiresPermissions(codes = TianjiProcessPermissions.READ)
    @GetMapping
    public ResponseEntity<ProcessStartReceiptDTO> receipt(@RequestParam MultiValueMap<String, String> parameters,
                                                          HttpServletRequest request) {
        var actor = access.require(TianjiProcessPermissions.START_RECEIPT_GET_API);
        requireNoBody(request);
        if (!parameters.keySet().equals(QUERY_PARAMETERS)
                || parameters.values().stream().anyMatch(values -> values.size() != 1)) {
            throw new IllegalArgumentException("Process START receipt query is invalid");
        }
        var query = new GetProcessStartReceiptQuery(parameters.getFirst("commandId"), parameters.getFirst("requestSha256"));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(processes.getStartReceipt(actor, query));
    }

    private static void requireNoBody(HttpServletRequest request) {
        try {
            if (request.getContentLengthLong() > 0 || request.getInputStream().read() != -1) {
                throw new IllegalArgumentException("Process START receipt does not accept a request body");
            }
        } catch (IOException unavailable) {
            throw new IllegalArgumentException("Process START receipt query is invalid");
        }
    }
}
