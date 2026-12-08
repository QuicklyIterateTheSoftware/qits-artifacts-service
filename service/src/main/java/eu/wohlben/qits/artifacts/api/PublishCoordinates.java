package eu.wohlben.qits.artifacts.api;

import eu.wohlben.qits.artifacts.control.MavenLayout;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * The coordinate a publish request writes, read from its path alone (qits-3549) — what {@link
 * PublishGuard} holds a token's {@code repository} claim against.
 *
 * <p>A coordinate is spelled the way a release names it ({@code release_origin}, {@code
 * content_hash}): maven {@code groupId:artifactId}, npm {@code @scope/name}, go the module path. An
 * SBOM names its package outright ({@code /artifacts/sboms/<type>/<name>/-/<version>}), so it maps
 * onto the coordinate of the package it describes and needs the same owner.
 *
 * <p><b>Null means "this request names no coordinate to hold"</b>, and the guard then lets it pass
 * to the route unchecked. That is right for every null this class returns: a maven {@code
 * maven-metadata.xml} PUT is read and discarded by the store, and a path the wire's own grammar
 * cannot parse is refused by the route with its own 400 or 404. Only the four wires qits-3549 names
 * are read; every other surface answers null.
 */
final class PublishCoordinates {

  private PublishCoordinates() {}

  /** One publishable coordinate. */
  record Coordinate(String type, String name) {
    @Override
    public String toString() {
      return type + " " + name;
    }
  }

  private static final String MAVEN = "/artifacts/maven/";
  private static final String NPM = "/artifacts/npm/";
  private static final String GO = "/artifacts/go/";
  private static final String SBOMS = "/artifacts/sboms/";

  /** The coordinate a normalized publish path writes, or null when it names none to hold. */
  static Coordinate of(String path) {
    if (path == null) {
      return null;
    }
    if (path.startsWith(MAVEN)) {
      return maven(afterRepository(path, MAVEN));
    }
    if (path.startsWith(NPM)) {
      return npm(afterRepository(path, NPM));
    }
    if (path.startsWith(GO)) {
      return go(afterRepository(path, GO));
    }
    if (path.startsWith(SBOMS)) {
      return sbom(path.substring(SBOMS.length()));
    }
    return null;
  }

  /** {@code <groups>/<artifact>/<version>/<file>}; metadata and its checksums name nothing. */
  private static Coordinate maven(String tail) {
    if (tail == null) {
      return null;
    }
    if (MavenLayout.fileOf(tail).startsWith(MavenLayout.METADATA)) {
      return null;
    }
    MavenLayout.ArtifactPath parsed = MavenLayout.parse(tail);
    return parsed == null
        ? null
        : new Coordinate("maven", parsed.groupId() + ":" + parsed.artifactId());
  }

  /**
   * {@code <pkg>} (the publish), {@code -/package/<pkg>/dist-tags/<tag>} (a dist-tag move), or
   * {@code <pkg>/-/<file>.tgz}. A scoped name arrives as {@code @scope/name} or {@code
   * @scope%2fname}; both are the one name.
   */
  private static Coordinate npm(String tail) {
    if (tail == null) {
      return null;
    }
    String pkg;
    if (tail.startsWith("-/package/")) {
      String rest = tail.substring("-/package/".length());
      int tags = rest.indexOf("/dist-tags");
      if (tags <= 0) {
        return null;
      }
      pkg = rest.substring(0, tags);
    } else if (tail.startsWith("-/")) {
      return null;
    } else {
      int file = tail.indexOf("/-/");
      pkg = file < 0 ? tail : tail.substring(0, file);
    }
    String name = percentDecoded(pkg);
    return name == null || name.isBlank() ? null : new Coordinate("npm", name);
  }

  /** {@code <escaped module>/@v/<version>.(mod|zip|info)}. */
  private static Coordinate go(String tail) {
    if (tail == null) {
      return null;
    }
    int at = tail.lastIndexOf("/@v/");
    if (at <= 0) {
      return null;
    }
    String module = goUnescaped(tail.substring(0, at));
    return module == null ? null : new Coordinate("go", module);
  }

  /** {@code <type>/<name>/-/<version>}, the name in either of its spellings. */
  private static Coordinate sbom(String tail) {
    int slash = tail.indexOf('/');
    int version = tail.lastIndexOf("/-/");
    if (slash <= 0 || version <= slash + 1) {
      return null;
    }
    String type = tail.substring(0, slash).toLowerCase(Locale.ROOT);
    String name = percentDecoded(tail.substring(slash + 1, version));
    return name == null || name.isBlank() ? null : new Coordinate(type, name);
  }

  /** The path after {@code <base><repository>/}, or null when there is nothing after it. */
  private static String afterRepository(String path, String base) {
    int slash = path.indexOf('/', base.length());
    if (slash < 0 || slash == path.length() - 1) {
      return null;
    }
    return path.substring(slash + 1);
  }

  /**
   * Decodes every {@code %XX} escape as UTF-8 and nothing else — a {@code +} stays a {@code +},
   * which {@code URLDecoder} would turn into a space. Null when an escape is malformed.
   */
  static String percentDecoded(String value) {
    if (value.indexOf('%') < 0) {
      return value;
    }
    ByteArrayOutputStream bytes = new ByteArrayOutputStream(value.length());
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if (c == '%') {
        if (i + 2 >= value.length()) {
          return null;
        }
        int hi = Character.digit(value.charAt(i + 1), 16);
        int lo = Character.digit(value.charAt(i + 2), 16);
        if (hi < 0 || lo < 0) {
          return null;
        }
        bytes.write((hi << 4) | lo);
        i += 2;
      } else {
        byte[] encoded = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
        bytes.write(encoded, 0, encoded.length);
      }
    }
    return bytes.toString(StandardCharsets.UTF_8);
  }

  /**
   * Undoes the GOPROXY case-encoding: {@code !x} is {@code X}. Null when a {@code !} is not
   * followed by a lowercase letter, which no Go client sends.
   */
  static String goUnescaped(String escaped) {
    if (escaped.indexOf('!') < 0) {
      return escaped;
    }
    StringBuilder out = new StringBuilder(escaped.length());
    for (int i = 0; i < escaped.length(); i++) {
      char c = escaped.charAt(i);
      if (c == '!') {
        if (i + 1 >= escaped.length()) {
          return null;
        }
        char next = escaped.charAt(++i);
        if (next < 'a' || next > 'z') {
          return null;
        }
        out.append(Character.toUpperCase(next));
      } else {
        out.append(c);
      }
    }
    return out.toString();
  }
}
