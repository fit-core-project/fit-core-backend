package com.fitcore.api.domain.user.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class PainAreas {
    @NotBlank
    @Size(max = 128)
    private String area;
    @Size(max = 1000)
    private String note;
}
