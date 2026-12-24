package top.egon.cola.platform.tianji.process.infrastructure.release.taxonomy;


import top.egon.cola.platform.tianji.process.application.port.ProcessTaxonomyUseCase;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AuthenticationCredentialsNotFoundException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.validation.annotation.Validated;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.BindProcessDefinitionClassificationCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.CreateProcessGroupCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.CreateProcessTypeCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.ProcessDefinitionClassificationDTO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.ProcessGroupDTO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.ProcessTaxonomyTreeDTO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.ProcessTypeDTO;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.UpdateProcessGroupCommand;
import top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy.UpdateProcessTypeCommand;
import top.egon.cola.platform.tianji.process.infrastructure.server.ProcessApiSchemaVerifier;
import top.egon.cola.platform.tianji.process.common.error.ProcessConflictException;
import top.egon.cola.platform.tianji.process.common.error.ProcessResourceNotFoundException;
import top.egon.cola.platform.tianji.process.common.identity.ProcessActor;
import top.egon.cola.platform.tianji.process.infrastructure.release.draft.ProcessDraftService;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

import static top.egon.cola.platform.tianji.process.infrastructure.release.taxonomy.ProcessTaxonomyStore.DEFAULT_GROUP_CODE;
import static top.egon.cola.platform.tianji.process.infrastructure.release.taxonomy.ProcessTaxonomyStore.DEFAULT_TYPE_CODE;

/** Tenant-scoped governance service for two-level process groups, types, and definition bindings. */
@Slf4j
@Validated
@Service("processTaxonomyService")
@ConditionalOnProperty(prefix = "stellar.tianji.process.api", name = "enabled", havingValue = "true")
@RequiredArgsConstructor(onConstructor_ = @Autowired)
public class ProcessTaxonomyService implements ProcessTaxonomyUseCase {
    static final String UNUSED_GROUP_CODE = "pg-[A-Za-z0-9_.-]{1,125}";
    static final String UNUSED_TYPE_CODE = "pt-[A-Za-z0-9_.-]{1,125}";
    private static final String ENABLED = "stellar.tianji.process.automation.enabled";

    @Qualifier("processTaxonomyStore") private final ProcessTaxonomyStore store;
    @Qualifier("processApiSchemaVerifier") private final ProcessApiSchemaVerifier verifier;
    @Qualifier("processDraftTransactionTemplate") private final TransactionTemplate transaction;
    @Qualifier("environment") private final Environment environment;

    public ProcessTaxonomyTreeDTO tree(@NotNull ProcessActor actor) {
        verify(actor);
        return inTransaction(() -> store.readTree(actor.tenantId()));
    }

    public ProcessGroupDTO createGroup(@NotNull ProcessActor actor, @NotNull @Valid CreateProcessGroupCommand command) {
        if (command == null || !validCommandId(command.getCommandId())) throw invalid();
        String name = normalizeName(command.getName());
        String description = normalizeDescription(command.getDescription());
        String commandId = command.getCommandId();
        verify(actor);
        return inTransaction(() -> {
            requireAdmission();
            Instant now = store.now();
            store.ensureDefaultTaxonomy(actor.tenantId(), now);
            var prior = store.findGroupByCommand(actor.tenantId(), commandId);
            if (prior.isPresent()) {
                var existing = prior.get();
                if (!name.equals(existing.name()) || !Objects.equals(description, existing.description())) {
                    throw new ProcessConflictException();
                }
                return store.groupProjection(actor.tenantId(), existing);
            }
            int sortOrder = store.nextGroupSortOrder(actor.tenantId());
            String groupCode = "pg-" + UUID.randomUUID();
            var created = store.insertGroup(actor.tenantId(), groupCode, name, description, sortOrder, commandId, now);
            return store.groupProjection(actor.tenantId(), created);
        });
    }

    public ProcessGroupDTO updateGroup(@NotNull ProcessActor actor,
                                       @NotNull @Pattern(regexp = GROUP_CODE) String groupCode,
                                       @NotNull @Valid UpdateProcessGroupCommand command) {
        if (command == null || !matches(groupCode, GROUP_CODE) || !validCommandId(command.getCommandId())) throw invalid();
        if (DEFAULT_GROUP_CODE.equals(groupCode) && !command.isEnabled()) throw invalid();
        String name = normalizeName(command.getName());
        String description = normalizeDescription(command.getDescription());
        String commandId = command.getCommandId();
        verify(actor);
        return inTransaction(() -> {
            requireAdmission();
            Instant now = store.now();
            if (DEFAULT_GROUP_CODE.equals(groupCode)) {
                store.ensureDefaultTaxonomy(actor.tenantId(), now);
            }
            var current = store.findGroup(actor.tenantId(), groupCode).orElseThrow(ProcessResourceNotFoundException::new);
            if (commandId.equals(current.lastCommandId())) {
                if (!name.equals(current.name()) || !Objects.equals(description, current.description())
                        || command.isEnabled() != current.enabled()) {
                    throw new ProcessConflictException();
                }
                return store.groupProjection(actor.tenantId(), current);
            }
            var updated = store.updateGroup(actor.tenantId(), groupCode, name, description, command.isEnabled(), commandId, now);
            return store.groupProjection(actor.tenantId(), updated);
        });
    }

    public ProcessTypeDTO createType(@NotNull ProcessActor actor,
                                     @NotNull @Pattern(regexp = GROUP_CODE) String groupCode,
                                     @NotNull @Valid CreateProcessTypeCommand command) {
        if (command == null || !matches(groupCode, GROUP_CODE) || !validCommandId(command.getCommandId())) throw invalid();
        String name = normalizeName(command.getName());
        String description = normalizeDescription(command.getDescription());
        String commandId = command.getCommandId();
        verify(actor);
        return inTransaction(() -> {
            requireAdmission();
            Instant now = store.now();
            store.ensureDefaultTaxonomy(actor.tenantId(), now);
            var prior = store.findTypeByCommand(actor.tenantId(), commandId);
            if (prior.isPresent()) {
                var existing = prior.get();
                if (!groupCode.equals(existing.groupCode()) || !name.equals(existing.name())
                        || !Objects.equals(description, existing.description())) {
                    throw new ProcessConflictException();
                }
                return store.typeProjection(actor.tenantId(), existing);
            }
            var group = store.findGroup(actor.tenantId(), groupCode).orElseThrow(ProcessResourceNotFoundException::new);
            if (!group.enabled()) throw new ProcessConflictException();
            int sortOrder = store.nextTypeSortOrder(actor.tenantId(), groupCode);
            String typeCode = "pt-" + UUID.randomUUID();
            var created = store.insertType(actor.tenantId(), typeCode, groupCode, name, description, sortOrder, commandId, now);
            return store.typeProjection(actor.tenantId(), created);
        });
    }

    public ProcessTypeDTO updateType(@NotNull ProcessActor actor,
                                     @NotNull @Pattern(regexp = GROUP_CODE) String groupCode,
                                     @NotNull @Pattern(regexp = TYPE_CODE) String typeCode,
                                     @NotNull @Valid UpdateProcessTypeCommand command) {
        if (command == null || !matches(groupCode, GROUP_CODE) || !matches(typeCode, TYPE_CODE)
                || !validCommandId(command.getCommandId())) throw invalid();
        if (DEFAULT_TYPE_CODE.equals(typeCode) && !command.isEnabled()) throw invalid();
        String name = normalizeName(command.getName());
        String description = normalizeDescription(command.getDescription());
        String commandId = command.getCommandId();
        verify(actor);
        return inTransaction(() -> {
            requireAdmission();
            Instant now = store.now();
            if (DEFAULT_GROUP_CODE.equals(groupCode)) {
                store.ensureDefaultTaxonomy(actor.tenantId(), now);
            }
            var current = store.findType(actor.tenantId(), groupCode, typeCode).orElseThrow(ProcessResourceNotFoundException::new);
            if (commandId.equals(current.lastCommandId())) {
                if (!name.equals(current.name()) || !Objects.equals(description, current.description())
                        || command.isEnabled() != current.enabled()) {
                    throw new ProcessConflictException();
                }
                return store.typeProjection(actor.tenantId(), current);
            }
            var updated = store.updateType(actor.tenantId(), groupCode, typeCode, name, description, command.isEnabled(), commandId, now);
            return store.typeProjection(actor.tenantId(), updated);
        });
    }

    public ProcessDefinitionClassificationDTO getClassification(
            @NotNull ProcessActor actor,
            @NotNull @Pattern(regexp = ProcessDraftService.DEFINITION_KEY) String definitionKey) {
        if (!matches(definitionKey, ProcessDraftService.DEFINITION_KEY)) throw invalid();
        verify(actor);
        return inTransaction(() -> store.getClassification(actor.tenantId(), definitionKey));
    }

    public ProcessDefinitionClassificationDTO bindClassification(
            @NotNull ProcessActor actor,
            @NotNull @Pattern(regexp = ProcessDraftService.DEFINITION_KEY) String definitionKey,
            @NotNull @Valid BindProcessDefinitionClassificationCommand command) {
        if (command == null || !matches(definitionKey, ProcessDraftService.DEFINITION_KEY)
                || !matches(command.getGroupCode(), GROUP_CODE)
                || !matches(command.getTypeCode(), TYPE_CODE)
                || !validCommandId(command.getCommandId())) throw invalid();
        verify(actor);
        return inTransaction(() -> {
            requireAdmission();
            Instant now = store.now();
            store.ensureDefaultTaxonomy(actor.tenantId(), now);
            return store.upsertClassification(
                    actor.tenantId(), definitionKey, command.getGroupCode(), command.getTypeCode(), command.getCommandId(), now);
        });
    }

    private void verify(ProcessActor actor) {
        if (actor == null) throw new AuthenticationCredentialsNotFoundException("Process actor is required");
        verifier.verifyTaxonomyV16();
    }

    private void requireAdmission() {
        if (!environment.getProperty(ENABLED, Boolean.class, false)) {
            throw new AccessDeniedException("Process automation taxonomy writes are not enabled");
        }
    }

    private <T> T inTransaction(Supplier<T> execute) {
        return Objects.requireNonNull(transaction.execute(status -> execute.get()));
    }

    private static String normalizeName(String raw) {
        if (raw == null) throw invalid();
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || !matches(trimmed, "[^\\p{Cc}]{1,64}")
                || !StandardCharsets.UTF_8.newEncoder().canEncode(trimmed)) {
            throw invalid();
        }
        return trimmed;
    }

    private static String normalizeDescription(String raw) {
        if (raw == null) return null;
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) return null;
        if (!matches(trimmed, "[^\\p{Cc}]{1,256}") || !StandardCharsets.UTF_8.newEncoder().canEncode(trimmed)) {
            throw invalid();
        }
        return trimmed;
    }

    private static boolean validCommandId(String value) {
        return matches(value, ProcessDraftService.COMMAND_ID);
    }

    private static boolean matches(String value, String regex) {
        return value != null && value.matches(regex);
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid process taxonomy request");
    }
}
