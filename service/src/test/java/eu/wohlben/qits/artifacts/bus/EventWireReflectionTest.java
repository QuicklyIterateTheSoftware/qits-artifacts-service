package eu.wohlben.qits.artifacts.bus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.eventstream.control.EventFrame;
import io.quarkus.runtime.annotations.RegisterForReflection;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/**
 * {@link EventWireReflection} lists what the native binary needs to bind a frame (qits-2990). On a
 * JVM every one of these binds unregistered, so only this test notices one left out — the live
 * binary did not, and settled the whole {@code SoftwareRelease} log as unreadable.
 */
class EventWireReflectionTest {

  /** Every durable listener in this package; a new one is added here with its payload records. */
  private static final List<Class<?>> LISTENERS = List.of(SoftwareReleaseOriginListener.class, SoftwareReleaseUnchangedListener.class);

  @Test
  void everyListenerPayloadRecordIsRegistered() {
    Set<String> registered = registeredTargets();
    Set<String> missing = new TreeSet<>();
    for (Class<?> listener : LISTENERS) {
      for (Class<?> nested : listener.getDeclaredClasses()) {
        if (nested.isRecord() && !registered.contains(nested.getName())) {
          missing.add(nested.getName());
        }
      }
    }
    assertEquals(
        Set.of(),
        missing,
        () -> "payload records absent from EventWireReflection, unreadable in the binary: " + missing);
  }

  @Test
  void theFrameAndTheCatchUpPageAreRegistered() {
    Set<String> registered = registeredTargets();
    assertTrue(registered.contains(EventFrame.class.getName()), "EventFrame");
    assertTrue(
        registered.contains("eu.wohlben.qits.eventstream.control.EventPage"),
        "EventPage, without which catch-up alone fails in the binary");
  }

  private static Set<String> registeredTargets() {
    RegisterForReflection annotation =
        EventWireReflection.class.getAnnotation(RegisterForReflection.class);
    Set<String> names = new TreeSet<>();
    for (Class<?> target : annotation.targets()) {
      names.add(target.getName());
    }
    names.addAll(List.of(annotation.classNames()));
    return names;
  }
}
