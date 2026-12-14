package io.hyperfoil.tools.jjq.quarkus.test;

import jakarta.json.bind.annotation.JsonbNumberFormat;
import jakarta.json.bind.annotation.JsonbTypeAdapter;

import java.math.BigDecimal;

/** JSON-B Tier 2 fixture: type adapter and number format through the bridge. */
public record JsonbRich(
        @JsonbTypeAdapter(JsonbRichValueAdapter.class) JsonbRichValue value,
        @JsonbNumberFormat("#0.00") BigDecimal amount) {}
