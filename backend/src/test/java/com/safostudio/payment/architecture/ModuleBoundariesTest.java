package com.safostudio.payment.architecture;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

class ModuleBoundariesTest {

  private static final Pattern INTERNAL_IMPORT =
      Pattern.compile(
          "^import (?:static )?com\\.safostudio\\.payment\\.([\\w.]+\\*?);", Pattern.MULTILINE);

  @Test
  void modulesAreAcyclicAndOwnTheirRepositories() throws IOException {
    Path sources = Path.of("src/main/java/com/safostudio/payment");
    if (!Files.isDirectory(sources)) {
      sources = Path.of("backend").resolve(sources);
    }

    Map<String, Set<String>> dependencies = new HashMap<>();
    List<String> violations = new ArrayList<>();
    try (var paths = Files.walk(sources)) {
      for (Path file : paths.filter(path -> path.toString().endsWith(".java")).toList()) {
        String[] relative = sources.relativize(file).toString().split("[/\\\\]");
        String sourceModule = relative.length == 1 ? "application" : module(relative);
        Set<String> targets =
            dependencies.computeIfAbsent(sourceModule, ignored -> new HashSet<>());
        var imports = INTERNAL_IMPORT.matcher(Files.readString(file));
        while (imports.find()) {
          String[] imported = imports.group(1).split("\\.");
          String targetModule = module(imported);
          if (sourceModule.equals(targetModule)) {
            continue;
          }
          targets.add(targetModule);
          if (List.of(imported).contains("repository")) {
            violations.add(sources.relativize(file) + " imports " + imports.group(1));
          }
        }
      }
    }

    for (String module : dependencies.keySet()) {
      if (canReachItself(module, dependencies)) {
        violations.add(module + " participates in a module dependency cycle");
      }
    }
    assertTrue(violations.isEmpty(), () -> String.join(System.lineSeparator(), violations));
  }

  private static String module(String[] parts) {
    return "ledger".equals(parts[0]) ? parts[0] + "." + parts[1] : parts[0];
  }

  private static boolean canReachItself(String module, Map<String, Set<String>> dependencies) {
    var pending = new ArrayDeque<>(dependencies.get(module));
    Set<String> visited = new HashSet<>();
    while (!pending.isEmpty()) {
      String target = pending.remove();
      if (module.equals(target)) {
        return true;
      }
      if (visited.add(target)) {
        pending.addAll(dependencies.getOrDefault(target, Set.of()));
      }
    }
    return false;
  }
}
