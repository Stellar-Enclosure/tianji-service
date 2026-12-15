package top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.experimental.Accessors;

import java.time.Instant;
import java.util.List;

@Data
@NoArgsConstructor
@AllArgsConstructor
@Accessors(chain = true)
@Builder
public class ProcessTaxonomyTreeDTO {

    @NotNull
    private Instant observedAt;
    @NotNull @Size(max = 256)
    private List<@NotNull @Valid ProcessGroupDTO> groups;
    @NotNull @Size(max = 5000)
    private List<@NotNull @Valid ProcessDefinitionClassificationDTO> definitions;
}
