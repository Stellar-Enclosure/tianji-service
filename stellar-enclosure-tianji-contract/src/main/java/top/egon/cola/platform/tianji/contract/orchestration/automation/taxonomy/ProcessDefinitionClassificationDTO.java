package top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.experimental.Accessors;

import java.time.Instant;

@Data
@NoArgsConstructor
@AllArgsConstructor
@Accessors(chain = true)
@Builder
public class ProcessDefinitionClassificationDTO {

    @NotNull @Pattern(regexp = "[A-Za-z_][A-Za-z0-9_.-]{0,127}")
    private String definitionKey;
    @NotNull @Pattern(regexp = "pg-[A-Za-z0-9_.-]{1,125}")
    private String groupCode;
    @NotBlank @Pattern(regexp = "[^\\p{Cc}]{1,64}")
    private String groupName;
    @NotNull @Pattern(regexp = "pt-[A-Za-z0-9_.-]{1,125}")
    private String typeCode;
    @NotBlank @Pattern(regexp = "[^\\p{Cc}]{1,64}")
    private String typeName;
    @JsonProperty(required = true)
    private boolean builtInFallback;
    @NotNull
    private Instant updatedAt;
}
