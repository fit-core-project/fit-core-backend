package com.fitcore.api.domain.nutrition.request;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import jakarta.validation.constraints.NotNull;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDate;

@Getter
@NoArgsConstructor
public class DietLogRequest {

    @NotNull
    private LocalDate logDate;

    @Size(max = 20)
    private String mealType;

    @Pattern(regexp = "(?:[01][0-9]|2[0-3]):[0-5][0-9]|")
    private String loggedAt; // "HH:mm" nullable

    @NotBlank
    @Size(max = 255)
    private String foodName;

    @DecimalMin("0.0") @DecimalMax("5000.0")
    private BigDecimal amountG;

    @Size(max = 50)
    private String amountRaw;

    @Min(0) @Max(5000)
    private Integer kcal;

    @DecimalMin("0.0") @DecimalMax("1000.0")
    private BigDecimal proteinG;

    @DecimalMin("0.0") @DecimalMax("1000.0")
    private BigDecimal carbsG;

    @DecimalMin("0.0") @DecimalMax("1000.0")
    private BigDecimal fatG;

    @DecimalMin("0.0") @DecimalMax("500.0")
    private BigDecimal sugarG;

    @DecimalMin("0.0") @DecimalMax("200.0")
    private BigDecimal fiberG;

    @Min(0) @Max(30000)
    private Integer sodiumMg;

    @NotBlank
    @Pattern(regexp = "manual|db|db_estimate|ai")
    private String source;
}
