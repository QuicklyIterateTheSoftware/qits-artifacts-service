package eu.wohlben.qits.artifacts.gc;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What a kept Go module version still needs: the hosted module versions its go.mod requires, to a
 * fixpoint (qits-3108).
 *
 * <p>Go's minimal version selection reads the go.mod of <b>every</b> version in the requirement
 * graph, not only the selected ones, so a version another kept version requires must stay — its
 * {@code .mod} at least, and the whole version, because a version is collected whole. The go.mod
 * graph is the whole graph: there is no parent and no BOM, and only the main module's {@code
 * replace} and {@code exclude} apply, so a dependency's own are ignored here as the go command
 * ignores them.
 *
 * <p><b>It fails closed</b>, like {@link MavenKeepClosure}: a reached version whose {@code .mod}
 * cannot be read, or holds a {@code require} this cannot parse, makes the result {@link
 * Incomplete}, and the adapter then keeps every Go identity that run. A partial closure is never a
 * deletion. A required version this store does not hold is not a gap: there is nothing to keep.
 */
final class GoKeepClosure {

  private GoKeepClosure() {}

  /** How the walk reads a version's go.mod. Null means the version has no stored {@code .mod}. */
  @FunctionalInterface
  interface Documents {
    byte[] mod(String identity) throws IOException;
  }

  sealed interface Result permits Closed, Incomplete {}

  /** Every hosted identity the walk reached from a seed, with the sentence that keeps it. */
  record Closed(Map<String, String> reached) implements Result {}

  /** The walk could not finish: which identity, and why. */
  record Incomplete(String identity, String reason) implements Result {}

  /**
   * Walks from {@code seeds} over {@code hosted}. Seeds themselves are not in {@link
   * Closed#reached()}: what keeps a seed is the seed's own rule.
   */
  static Result from(Set<String> seeds, Set<String> hosted, Documents documents) {
    Map<String, String> reached = new LinkedHashMap<>();
    Deque<String> queue = new ArrayDeque<>();
    for (String seed : seeds) {
      if (hosted.contains(seed)) {
        queue.add(seed);
      }
    }
    Set<String> visited = new java.util.HashSet<>(queue);
    while (!queue.isEmpty()) {
      String identity = queue.poll();
      byte[] mod;
      try {
        mod = documents.mod(identity);
      } catch (IOException | RuntimeException unreadable) {
        return new Incomplete(identity, "its go.mod could not be read: " + unreadable.getMessage());
      }
      if (mod == null) {
        return new Incomplete(identity, "it has no stored go.mod");
      }
      List<String[]> requires;
      try {
        requires = requires(new String(mod, StandardCharsets.UTF_8));
      } catch (IllegalArgumentException unparseable) {
        return new Incomplete(identity, "its go.mod does not parse: " + unparseable.getMessage());
      }
      for (String[] require : requires) {
        String needed = require[0] + GoModulesGcAdapter.AT + require[1];
        if (!hosted.contains(needed) || !visited.add(needed)) {
          continue;
        }
        if (!seeds.contains(needed)) {
          reached.put(needed, "required by the go.mod of " + identity + ", which is kept");
        }
        queue.add(needed);
      }
    }
    return new Closed(reached);
  }

  /**
   * The {@code require} directives of a go.mod, each {@code [module, version]}: the single-line
   * form and the block form, quoted paths unquoted, comments dropped.
   *
   * @throws IllegalArgumentException a {@code require} line that is not a module and a version
   */
  static List<String[]> requires(String goMod) {
    List<String[]> requires = new ArrayList<>();
    boolean inBlock = false;
    for (String raw : goMod.split("\\R")) {
      String line = stripComment(raw).strip();
      if (line.isEmpty()) {
        continue;
      }
      if (inBlock) {
        if (line.equals(")")) {
          inBlock = false;
          continue;
        }
        requires.add(requirement(line));
        continue;
      }
      if (!line.startsWith("require")) {
        continue;
      }
      String rest = line.substring("require".length());
      if (!rest.isEmpty() && !Character.isWhitespace(rest.charAt(0)) && rest.charAt(0) != '(') {
        continue; // another keyword that starts with "require"
      }
      rest = rest.strip();
      if (rest.equals("(")) {
        inBlock = true;
      } else if (rest.startsWith("(") && rest.endsWith(")")) {
        String inner = rest.substring(1, rest.length() - 1).strip();
        if (!inner.isEmpty()) {
          requires.add(requirement(inner));
        }
      } else {
        requires.add(requirement(rest));
      }
    }
    if (inBlock) {
      throw new IllegalArgumentException("a require block is not closed");
    }
    return requires;
  }

  private static String[] requirement(String text) {
    String[] parts = text.split("\\s+");
    if (parts.length != 2) {
      throw new IllegalArgumentException("'" + text + "' is not <module> <version>");
    }
    return new String[] {unquote(parts[0]), unquote(parts[1])};
  }

  private static String unquote(String token) {
    if (token.length() >= 2 && token.startsWith("\"") && token.endsWith("\"")) {
      return token.substring(1, token.length() - 1);
    }
    return token;
  }

  private static String stripComment(String line) {
    int comment = line.indexOf("//");
    return comment < 0 ? line : line.substring(0, comment);
  }
}
