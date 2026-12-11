package com.safostudio.payment.diagnostics;

import com.safostudio.payment.diagnostics.SandboxDiagnostics.Proposal;
import java.util.Set;
import tools.jackson.databind.JsonNode;

interface DiagnosticModel {
  String name();

  String choose(JsonNode facts, Set<Proposal> options) throws Unavailable, InvalidResponse;

  final class Unavailable extends Exception {}

  final class InvalidResponse extends Exception {}
}
