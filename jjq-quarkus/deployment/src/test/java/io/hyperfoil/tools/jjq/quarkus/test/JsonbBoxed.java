package io.hyperfoil.tools.jjq.quarkus.test;

import jakarta.json.bind.annotation.JsonbTypeAdapter;

@JsonbTypeAdapter(JsonbBoxedAdapter.class)
public record JsonbBoxed(int cents) {}
