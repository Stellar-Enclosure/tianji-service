package top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.experimental.Accessors;

@Data
@NoArgsConstructor
@AllArgsConstructor
@Accessors(chain = true)
@Builder
public class BindProcessDefinitionClassificationCommand {

    @NotNull @Pattern(regexp = "pg-[A-Za-z0-9_.-]{1,125}")
    private String groupCode;
    @NotNull @Pattern(regexp = "pt-[A-Za-z0-9_.-]{1,125}")
    private String typeCode;
    @NotNull @Pattern(regexp = "[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}")
    private String commandId;
}
