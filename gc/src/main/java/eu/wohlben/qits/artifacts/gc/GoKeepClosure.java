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
import eu.wohlben.qits.artifacts.control.GoModulePath;
import eu.wohlben.qits.artifacts.control.GoVersion;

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
 * cannot be read, or holds anything {@link #requires} does not fully understand, makes the result
 * {@link Incomplete}, and the adapter then keeps every Go identity that run. A partial closure is never a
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

  /** The go.mod verbs this parser knows. Any other verb makes the walk incomplete. */
  private static final java.util.Set<String> VERBS =
      java.util.Set.of(
          "module", "go", "toolchain", "godebug", "require", "exclude", "replace", "retract",
          "tool", "ignore");

  /**
   * The {@code require} directives of a go.mod, each {@code [module, version]}: the single-line
   * form and the block form, with interpreted ("...") and raw (`...`) strings decoded the way Go
   * decodes them, and comments dropped.
   *
   * <p><b>Strict, and that is the safety rule.</b> A require the parser skipped would drop out of
   * the closure and let GC delete a version that is still required. So anything it does not fully
   * understand is a throw, which the walk turns into {@link Incomplete}: a token that does not
   * lex, an unknown verb, a line in a require block that is not exactly a module and a version, a
   * module path that breaks Go's rules, a version that is not canonical semver, an unclosed block.
   * Lines of the other directives must lex too; their content is not used.
   *
   * @throws IllegalArgumentException anything this does not fully understand
   */
  static List<String[]> requires(String goMod) {
    List<String[]> requires = new ArrayList<>();
    String block = null;
    int number = 0;
    for (String raw : goMod.split("\\R", -1)) {
      number++;
      List<String> tokens = tokens(raw, number);
      if (tokens.isEmpty()) {
        continue;
      }
      if (block != null) {
        if (tokens.size() == 1 && tokens.get(0).equals(")")) {
          block = null;
          continue;
        }
        if (tokens.contains("(") || tokens.contains(")")) {
          throw new IllegalArgumentException("line " + number + ": a parenthesis inside a block");
        }
        if (block.equals("require")) {
          requires.add(requirement(tokens, number));
        }
        continue;
      }
      String verb = tokens.get(0);
      if (!VERBS.contains(verb)) {
        throw new IllegalArgumentException("line " + number + ": unknown directive '" + verb + "'");
      }
      List<String> rest = tokens.subList(1, tokens.size());
      if (rest.size() == 1 && rest.get(0).equals("(")) {
        block = verb;
        continue;
      }
      if (rest.contains("(") || rest.contains(")")) {
        throw new IllegalArgumentException("line " + number + ": a parenthesis this does not read");
      }
      if (verb.equals("require")) {
        requires.add(requirement(rest, number));
      }
    }
    if (block != null) {
      throw new IllegalArgumentException("a " + block + " block is not closed");
    }
    return requires;
  }

  private static String[] requirement(List<String> tokens, int number) {
    if (tokens.size() != 2) {
      throw new IllegalArgumentException(
          "line " + number + ": a require is not <module> <version>: " + tokens);
    }
    String module = tokens.get(0);
    String version = tokens.get(1);
    String invalid = GoModulePath.check(module);
    if (invalid != null) {
      throw new IllegalArgumentException(
          "line " + number + ": invalid module path '" + module + "': " + invalid);
    }
    if (GoVersion.parse(version) == null) {
      throw new IllegalArgumentException(
          "line " + number + ": '" + version + "' is not a canonical semantic version");
    }
    return new String[] {module, version};
  }

  /**
   * One line's tokens: bare words, decoded strings, and {@code (} / {@code )} as tokens of their
   * own. A {@code //} outside a string ends the line. A string not closed on its line is a throw.
   */
  static List<String> tokens(String line, int number) {
    List<String> tokens = new ArrayList<>();
    int i = 0;
    int n = line.length();
    while (i < n) {
      char c = line.charAt(i);
      if (c == ' ' || c == '\t' || c == '\r' || c == '\uFEFF') {
        i++;
      } else if (c == '/' && i + 1 < n && line.charAt(i + 1) == '/') {
        break;
      } else if (c == '(' || c == ')') {
        tokens.add(String.valueOf(c));
        i++;
      } else if (c == '`') {
        int close = line.indexOf('`', i + 1);
        if (close < 0) {
          throw new IllegalArgumentException("line " + number + ": a raw string is not closed");
        }
        tokens.add(line.substring(i + 1, close));
        i = close + 1;
      } else if (c == '"') {
        StringBuilder value = new StringBuilder();
        i = interpreted(line, i + 1, value, number);
        tokens.add(value.toString());
      } else {
        int start = i;
        while (i < n) {
          char d = line.charAt(i);
          if (d == ' ' || d == '\t' || d == '\r' || d == '(' || d == ')' || d == '"' || d == '`'
              || (d == '/' && i + 1 < n && line.charAt(i + 1) == '/')) {
            break;
          }
          if (Character.isISOControl(d)) {
            throw new IllegalArgumentException("line " + number + ": a control character");
          }
          i++;
        }
        tokens.add(line.substring(start, i));
      }
    }
    return tokens;
  }

  /** Decodes a Go interpreted string from {@code i}, after its quote; returns past the close. */
  private static int interpreted(String line, int i, StringBuilder out, int number) {
    int n = line.length();
    while (i < n) {
      char c = line.charAt(i);
      if (c == '"') {
        return i + 1;
      }
      if (c != '\\') {
        out.append(c);
        i++;
        continue;
      }
      if (i + 1 >= n) {
        break;
      }
      char e = line.charAt(i + 1);
      switch (e) {
        case 'a' -> { out.append('\u0007'); i += 2; }
        case 'b' -> { out.append('\b'); i += 2; }
        case 'f' -> { out.append('\f'); i += 2; }
        case 'n' -> { out.append('\n'); i += 2; }
        case 'r' -> { out.append('\r'); i += 2; }
        case 't' -> { out.append('\t'); i += 2; }
        case 'v' -> { out.append('\u000B'); i += 2; }
        case '\\' -> { out.append('\\'); i += 2; }
        case '"' -> { out.append('"'); i += 2; }
        case 'x' -> { out.append((char) hex(line, i + 2, 2, number)); i += 4; }
        case 'u' -> { out.appendCodePoint(hex(line, i + 2, 4, number)); i += 6; }
        case 'U' -> { out.appendCodePoint(hex(line, i + 2, 8, number)); i += 10; }
        default -> {
          if (e >= '0' && e <= '7' && i + 3 < n) {
            String octal = line.substring(i + 1, i + 4);
            if (!octal.matches("[0-7]{3}") || Integer.parseInt(octal, 8) > 255) {
              throw new IllegalArgumentException("line " + number + ": a bad octal escape");
            }
            out.append((char) Integer.parseInt(octal, 8));
            i += 4;
          } else {
            throw new IllegalArgumentException("line " + number + ": unknown escape \\" + e);
          }
        }
      }
    }
    throw new IllegalArgumentException("line " + number + ": a quoted string is not closed");
  }

  private static int hex(String line, int from, int digits, int number) {
    if (from + digits > line.length()) {
      throw new IllegalArgumentException("line " + number + ": a short hex escape");
    }
    String text = line.substring(from, from + digits);
    if (!text.matches("[0-9A-Fa-f]+")) {
      throw new IllegalArgumentException("line " + number + ": a bad hex escape");
    }
    long value = Long.parseLong(text, 16);
    if (value > Character.MAX_CODE_POINT || (value >= 0xD800 && value <= 0xDFFF)) {
      throw new IllegalArgumentException("line " + number + ": an escape outside Unicode");
    }
    return (int) value;
  }
}
