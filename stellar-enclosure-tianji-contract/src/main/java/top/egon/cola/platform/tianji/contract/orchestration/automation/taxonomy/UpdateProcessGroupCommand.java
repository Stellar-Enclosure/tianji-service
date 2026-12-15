package top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.NotBlank;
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
public class UpdateProcessGroupCommand {

    @NotBlank @Pattern(regexp = "[^\\p{Cc}]{1,64}")
    private String name;
    @JsonInclude(JsonInclude.Include.ALWAYS) @Pattern(regexp = "[^\\p{Cc}]{0,256}")
    private String description;
    @JsonProperty(required = true)
    private boolean enabled;
    @NotNull @Pattern(regexp = "[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}")
    private String commandId;
}
