package top.egon.cola.platform.tianji.contract.orchestration.automation.taxonomy;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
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
public class ProcessGroupDTO {

    @NotNull @Pattern(regexp = "pg-[A-Za-z0-9_.-]{1,125}")
    private String groupCode;
    @NotBlank @Pattern(regexp = "[^\\p{Cc}]{1,64}")
    private String name;
    @JsonInclude(JsonInclude.Include.ALWAYS) @Pattern(regexp = "[^\\p{Cc}]{0,256}")
    private String description;
    @JsonProperty(required = true)
    private boolean builtIn;
    @JsonProperty(required = true)
    private boolean enabled;
    @Min(0)
    private int definitionCount;
    @NotNull
    private Instant createdAt;
    @NotNull
    private Instant updatedAt;
    @NotNull @Size(max = 512)
    private List<@NotNull @Valid ProcessTypeDTO> types;
}
