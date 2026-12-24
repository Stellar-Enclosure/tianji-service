package top.egon.cola.platform.tianji.agent.application.port;

import jakarta.validation.Valid;
import top.egon.cola.platform.tianji.agent.domain.memory.MemoryOperationContext;
import top.egon.cola.platform.tianji.contract.memory.CorrectMemoryCommand;
import top.egon.cola.platform.tianji.contract.memory.ForgetMemoryCommand;
import top.egon.cola.platform.tianji.contract.memory.GetMemoryQuery;
import top.egon.cola.platform.tianji.contract.memory.MemoryCandidatePageDTO;
import top.egon.cola.platform.tianji.contract.memory.MemoryCandidateQuery;
import top.egon.cola.platform.tianji.contract.memory.MemoryEntryDTO;
import top.egon.cola.platform.tianji.contract.memory.MemoryMergePageDTO;
import top.egon.cola.platform.tianji.contract.memory.MemoryMergeQuery;
import top.egon.cola.platform.tianji.contract.memory.MemoryMutationResultDTO;
import top.egon.cola.platform.tianji.contract.memory.MemoryRetrievalPageDTO;
import top.egon.cola.platform.tianji.contract.memory.MemoryRetrievalQuery;
import top.egon.cola.platform.tianji.contract.memory.UpsertMemoryCommand;

import java.util.List;

public interface MemoryServicePort {
    MemoryEntryDTO get(MemoryOperationContext context, GetMemoryQuery query);
    MemoryRetrievalPageDTO retrieve(MemoryOperationContext context, MemoryRetrievalQuery query);
    MemoryCandidatePageDTO candidates(MemoryOperationContext context, MemoryCandidateQuery query);
    MemoryMutationResultDTO replayCommittedUpsert(MemoryOperationContext context, @Valid UpsertMemoryCommand command);
    MemoryMutationResultDTO replayCommittedCorrection(MemoryOperationContext context, @Valid CorrectMemoryCommand command);
    MemoryMutationResultDTO replayCommittedForget(MemoryOperationContext context, @Valid ForgetMemoryCommand command);
    MemoryMergePageDTO mergeSuggestions(MemoryOperationContext context, MemoryMergeQuery query);
    List<String> policyReferences();
    List<MemoryMutationResultDTO> replayCommittedUpserts(MemoryOperationContext context, List<@Valid UpsertMemoryCommand> requested);
    MemoryMutationResultDTO upsert(MemoryOperationContext context, UpsertMemoryCommand command);
}
