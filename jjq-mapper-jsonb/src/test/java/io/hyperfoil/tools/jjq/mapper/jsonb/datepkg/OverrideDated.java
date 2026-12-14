package io.hyperfoil.tools.jjq.mapper.jsonb.datepkg;

import jakarta.json.bind.annotation.JsonbDateFormat;
import java.time.LocalDate;

public record OverrideDated(@JsonbDateFormat("##default") LocalDate day) {}
