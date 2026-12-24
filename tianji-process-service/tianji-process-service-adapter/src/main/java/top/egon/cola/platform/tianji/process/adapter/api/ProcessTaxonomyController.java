package top.egon.cola.platform.tianji.process.adapter.api;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Pattern;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import top.egon.cola.component.yuheng.openapi.annotation.EgonApiCatalog;
import top.egon.cola.component.yuheng.openapi.annotation.EgonGatewayPolicy;
import top.egon.cola.platform.tianji.contract.orchestration.OrchestrationErrorDTO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.BindProcessDefinitionClassificationCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.CreateProcessGroupCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.CreateProcessTypeCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.ProcessDefinitionClassificationDTO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.ProcessGroupDTO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.ProcessTaxonomyTreeDTO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.ProcessTypeDTO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.UpdateProcessGroupCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.UpdateProcessTypeCommand;
import top.egon.cola.platform.tianji.process.application.port.ProcessDraftUseCase;
import top.egon.cola.platform.tianji.process.application.port.ProcessTaxonomyUseCase;
import top.egon.cola.platform.tianji.process.application.security.TianjiProcessAccess;
import top.egon.cola.platform.tianquan.auth.starter.datascope.TianquanDataScope;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.PermissionManifest;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.PermissionMode;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.ResourceType;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.annotation.PermissionResource;
import top.egon.cola.platform.tianquan.jianshen.contract.permission.annotation.RequiresPermissions;

import java.io.IOException;

import static top.egon.cola.platform.tianji.process.adapter.security.TianjiProcessPermissions.DEFINITION_CLASSIFICATION_BIND_API;
import static top.egon.cola.platform.tianji.process.adapter.security.TianjiProcessPermissions.DEFINITION_CLASSIFICATION_GET_API;
import static top.egon.cola.platform.tianji.process.adapter.security.TianjiProcessPermissions.PROCESS_GROUP_CREATE_API;
import static top.egon.cola.platform.tianji.process.adapter.security.TianjiProcessPermissions.PROCESS_GROUP_TREE_API;
import static top.egon.cola.platform.tianji.process.adapter.security.TianjiProcessPermissions.PROCESS_GROUP_UPDATE_API;
import static top.egon.cola.platform.tianji.process.adapter.security.TianjiProcessPermissions.PROCESS_TYPE_CREATE_API;
import static top.egon.cola.platform.tianji.process.adapter.security.TianjiProcessPermissions.PROCESS_TYPE_UPDATE_API;
import static top.egon.cola.platform.tianji.process.adapter.security.TianjiProcessPermissions.RELEASE_PUBLISH;
import static top.egon.cola.platform.tianji.process.adapter.security.TianjiProcessPermissions.RELEASE_PUBLISH_SCOPE;
import static top.egon.cola.platform.tianji.process.adapter.security.TianjiProcessPermissions.RELEASE_READ;
import static top.egon.cola.platform.tianji.process.adapter.security.TianjiProcessPermissions.RELEASE_READ_SCOPE;

@Slf4j
@Validated
@RestController("processTaxonomyController")
@RequestMapping(produces = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnProperty(prefix = "stellar.tianji.process.api", name = "enabled", havingValue = "true")
@Tag(name = "tianji-process")
@EgonApiCatalog(
        businessDomainCode = "xingyuan",
        businessDomainName = "平台治理域",
        entityDomainCode = "tianji-process",
        entityDomainName = "天机流程与案例编排实体域",
        interfaceGroupCode = "tianji-process")
@RequiredArgsConstructor(onConstructor_ = @Autowired)
@TianquanDataScope(menu = "tianji.page.defs")
public class ProcessTaxonomyController {
    public static final String GROUPS_PATH = "/api/tianji/v2/process-groups";
    public static final String GROUP_PATH = GROUPS_PATH + "/{groupCode}";
    public static final String TYPES_PATH = GROUP_PATH + "/types";
    public static final String TYPE_PATH = TYPES_PATH + "/{typeCode}";
    public static final String DEFINITION_CLASSIFICATION_PATH = "/api/tianji/v2/process-definitions/{definitionKey}/classification";
    private static final String PAGE = "tianji.process.permissions";

    @Qualifier("tianjiProcessAccess") private final TianjiProcessAccess access;
    @Qualifier("processTaxonomyService") private final ProcessTaxonomyUseCase service;

    @Operation(operationId = "tianji.process.taxonomy.tree", summary = "List tenant process groups, types, and definition classifications")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = PROCESS_GROUP_TREE_API, type = ResourceType.API, labelPage = PAGE, labelKey = "api.taxonomy.tree",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER, PermissionManifest.PrincipalType.SERVICE},
            oauthScopes = {RELEASE_PUBLISH_SCOPE, RELEASE_READ_SCOPE})
    @RequiresPermissions(mode = PermissionMode.ANY, codes = {RELEASE_PUBLISH, RELEASE_READ})
    @TianquanDataScope(menu = "tianji.page.defs", fallbackMenus = {"tianji.page.dashboard"})
    @GetMapping(GROUPS_PATH)
    public ResponseEntity<ProcessTaxonomyTreeDTO> tree(HttpServletRequest request) {
        var actor = access.require(PROCESS_GROUP_TREE_API);
        requireNoParameters(request);
        requireNoBody(request);
        return noStore(service.tree(actor));
    }

    @Operation(operationId = "tianji.process.taxonomy.createGroup", summary = "Create tenant process group")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = PROCESS_GROUP_CREATE_API, type = ResourceType.API, labelPage = PAGE, labelKey = "api.taxonomy.group.create",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER, PermissionManifest.PrincipalType.SERVICE},
            oauthScopes = RELEASE_PUBLISH_SCOPE)
    @RequiresPermissions(codes = RELEASE_PUBLISH)
    @TianquanDataScope(menu = "tianji.page.defs", action = "tianji:proc:edit", mode = TianquanDataScope.Mode.WRITE)
    @PostMapping(path = GROUPS_PATH, consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ProcessGroupDTO> createGroup(@Valid @RequestBody CreateProcessGroupCommand command,
                                                       HttpServletRequest request) {
        var actor = access.require(PROCESS_GROUP_CREATE_API);
        requireNoParameters(request);
        return noStore(service.createGroup(actor, command));
    }

    @Operation(operationId = "tianji.process.taxonomy.updateGroup", summary = "Update tenant process group")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = PROCESS_GROUP_UPDATE_API, type = ResourceType.API, labelPage = PAGE, labelKey = "api.taxonomy.group.update",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER, PermissionManifest.PrincipalType.SERVICE},
            oauthScopes = RELEASE_PUBLISH_SCOPE)
    @RequiresPermissions(codes = RELEASE_PUBLISH)
    @TianquanDataScope(menu = "tianji.page.defs", action = "tianji:proc:edit", mode = TianquanDataScope.Mode.WRITE)
    @PutMapping(path = GROUP_PATH, consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ProcessGroupDTO> updateGroup(
            @PathVariable("groupCode") @Pattern(regexp = ProcessTaxonomyUseCase.GROUP_CODE) String groupCode,
            @Valid @RequestBody UpdateProcessGroupCommand command,
            HttpServletRequest request) {
        var actor = access.require(PROCESS_GROUP_UPDATE_API);
        requireNoParameters(request);
        return noStore(service.updateGroup(actor, groupCode, command));
    }

    @Operation(operationId = "tianji.process.taxonomy.createType", summary = "Create process type under a process group")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = PROCESS_TYPE_CREATE_API, type = ResourceType.API, labelPage = PAGE, labelKey = "api.taxonomy.type.create",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER, PermissionManifest.PrincipalType.SERVICE},
            oauthScopes = RELEASE_PUBLISH_SCOPE)
    @RequiresPermissions(codes = RELEASE_PUBLISH)
    @TianquanDataScope(menu = "tianji.page.defs", action = "tianji:proc:edit", mode = TianquanDataScope.Mode.WRITE)
    @PostMapping(path = TYPES_PATH, consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ProcessTypeDTO> createType(
            @PathVariable("groupCode") @Pattern(regexp = ProcessTaxonomyUseCase.GROUP_CODE) String groupCode,
            @Valid @RequestBody CreateProcessTypeCommand command,
            HttpServletRequest request) {
        var actor = access.require(PROCESS_TYPE_CREATE_API);
        requireNoParameters(request);
        return noStore(service.createType(actor, groupCode, command));
    }

    @Operation(operationId = "tianji.process.taxonomy.updateType", summary = "Update process type under a process group")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = PROCESS_TYPE_UPDATE_API, type = ResourceType.API, labelPage = PAGE, labelKey = "api.taxonomy.type.update",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER, PermissionManifest.PrincipalType.SERVICE},
            oauthScopes = RELEASE_PUBLISH_SCOPE)
    @RequiresPermissions(codes = RELEASE_PUBLISH)
    @TianquanDataScope(menu = "tianji.page.defs", action = "tianji:proc:edit", mode = TianquanDataScope.Mode.WRITE)
    @PutMapping(path = TYPE_PATH, consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ProcessTypeDTO> updateType(
            @PathVariable("groupCode") @Pattern(regexp = ProcessTaxonomyUseCase.GROUP_CODE) String groupCode,
            @PathVariable("typeCode") @Pattern(regexp = ProcessTaxonomyUseCase.TYPE_CODE) String typeCode,
            @Valid @RequestBody UpdateProcessTypeCommand command,
            HttpServletRequest request) {
        var actor = access.require(PROCESS_TYPE_UPDATE_API);
        requireNoParameters(request);
        return noStore(service.updateType(actor, groupCode, typeCode, command));
    }

    @Operation(operationId = "tianji.process.taxonomy.getClassification", summary = "Get process definition classification")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = DEFINITION_CLASSIFICATION_GET_API, type = ResourceType.API, labelPage = PAGE,
            labelKey = "api.taxonomy.definition.get",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER, PermissionManifest.PrincipalType.SERVICE},
            oauthScopes = {RELEASE_PUBLISH_SCOPE, RELEASE_READ_SCOPE})
    @RequiresPermissions(mode = PermissionMode.ANY, codes = {RELEASE_PUBLISH, RELEASE_READ})
    @GetMapping(DEFINITION_CLASSIFICATION_PATH)
    public ResponseEntity<ProcessDefinitionClassificationDTO> getClassification(
            @PathVariable("definitionKey") @Pattern(regexp = ProcessDraftUseCase.DEFINITION_KEY) String definitionKey,
            HttpServletRequest request) {
        var actor = access.require(DEFINITION_CLASSIFICATION_GET_API);
        requireNoParameters(request);
        requireNoBody(request);
        return noStore(service.getClassification(actor, definitionKey));
    }

    @Operation(operationId = "tianji.process.taxonomy.bindClassification", summary = "Bind process definition to group and type")
    @EgonGatewayPolicy(exposure = EgonGatewayPolicy.Exposure.EXTERNAL)
    @PermissionResource(key = DEFINITION_CLASSIFICATION_BIND_API, type = ResourceType.API, labelPage = PAGE,
            labelKey = "api.taxonomy.definition.bind",
            allowedPrincipals = {PermissionManifest.PrincipalType.USER, PermissionManifest.PrincipalType.SERVICE},
            oauthScopes = RELEASE_PUBLISH_SCOPE)
    @RequiresPermissions(codes = RELEASE_PUBLISH)
    @TianquanDataScope(menu = "tianji.page.defs", action = "tianji:proc:edit", mode = TianquanDataScope.Mode.WRITE)
    @PutMapping(path = DEFINITION_CLASSIFICATION_PATH, consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ProcessDefinitionClassificationDTO> bindClassification(
            @PathVariable("definitionKey") @Pattern(regexp = ProcessDraftUseCase.DEFINITION_KEY) String definitionKey,
            @Valid @RequestBody BindProcessDefinitionClassificationCommand command,
            HttpServletRequest request) {
        var actor = access.require(DEFINITION_CLASSIFICATION_BIND_API);
        requireNoParameters(request);
        return noStore(service.bindClassification(actor, definitionKey, command));
    }

    @ExceptionHandler({MethodArgumentNotValidException.class, ConstraintViolationException.class})
    ResponseEntity<OrchestrationErrorDTO> invalidInput() {
        return ProcessApiErrors.error(HttpStatus.BAD_REQUEST, "TIANJI_INVALID_COMMAND");
    }

    @ExceptionHandler(HandlerMethodValidationException.class)
    ResponseEntity<OrchestrationErrorDTO> invalidMethod(HandlerMethodValidationException failure) {
        return failure.isForReturnValue()
                ? ProcessApiErrors.error(HttpStatus.INTERNAL_SERVER_ERROR, "TIANJI_INTERNAL_ERROR")
                : invalidInput();
    }

    private static void requireNoParameters(HttpServletRequest request) {
        if (!request.getParameterMap().isEmpty()) throw invalid();
    }

    private static void requireNoBody(HttpServletRequest request) {
        try {
            if (request.getContentLengthLong() > 0 || request.getInputStream().read() != -1) throw invalid();
        } catch (IOException unreadable) {
            throw invalid();
        }
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid process taxonomy request");
    }

    private static <T> ResponseEntity<T> noStore(T result) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    }
}
