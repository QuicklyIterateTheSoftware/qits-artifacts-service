package eu.wohlben.qits.go;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** (Copied from qits-registries-go's suite: the modules share no test classpath.) Builds the smallest real module zips and go.mod files a test needs. */
public final class TinyModule {

  private static final long FIXED_TIME = 1_764_547_200_000L;

  private TinyModule() {}

  public static byte[] goMod(String module) {
    return ("module " + module + "\n\ngo 1.24\n").getBytes(StandardCharsets.UTF_8);
  }

  /** A zip in Go's layout: go.mod and one source file under {@code <module>@<version>/}. */
  public static byte[] zip(String module, String version) {
    Map<String, byte[]> entries = new LinkedHashMap<>();
    String prefix = module + "@" + version + "/";
    entries.put(prefix + "go.mod", goMod(module));
    entries.put(
        prefix + "hello.go",
        "package hello\n\nfunc Hello() string { return \"hi\" }\n".getBytes(StandardCharsets.UTF_8));
    return zip(entries);
  }

  /** A zip of exactly these entries, byte-for-byte the same on every call. */
  public static byte[] zip(Map<String, byte[]> entries) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try (ZipOutputStream zip = new ZipOutputStream(out)) {
      for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
        ZipEntry zipEntry = new ZipEntry(entry.getKey());
        // A fixed time, so the same entries always give the same bytes (Go's zips do the same).
        zipEntry.setTime(FIXED_TIME);
        zip.putNextEntry(zipEntry);
        zip.write(entry.getValue());
        zip.closeEntry();
      }
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
    return out.toByteArray();
  }
}
