package eu.wohlben.qits.artifacts.contracts.consumer;

import eu.wohlben.qits.artifacts.bus.SoftwareReleaseOriginListener;
import eu.wohlben.qits.artifacts.bus.SoftwareReleaseUnchangedListener;
import eu.wohlben.qits.eventstream.contracts.EventstreamPact;
import java.nio.file.Path;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/**
 * <b>What qits-eventstream asks qits-events on this service's behalf</b> (qits-2990): the catch-up
 * reads of the two durable listeners, {@code bus/SoftwareReleaseOriginListener} and {@code
 * bus/SoftwareReleaseUnchangedListener} (qits-3598) — both replay from the epoch, so there is no
 * initialize row, and nothing here publishes — pacted against the library
 * version this repository pins and committed as {@code
 * pacts/qits-artifacts-service_qits-eventstream-javalib_qits-events-service.json}. The guard fails
 * naming any listener or {@code QitsEventBus} user in this module's classes left out here.
 *
 * <p>Not one of {@link ConsumerContract}'s rows: those are this service's own HTTP clients, and the
 * library's calls are the library's kit's to describe.
 */
class EventstreamPactTest {

  static final EventstreamPact PACT =
      EventstreamPact.forConsumer("qits-artifacts-service")
          .listeners(new SoftwareReleaseOriginListener(), new SoftwareReleaseUnchangedListener())
          .publishes(false)
          .guard(Path.of("target/classes"));

  @TestFactory
  Stream<DynamicTest> rows() {
    return PACT.tests();
  }

  @Test
  void pactFile() {
    PACT.compareOrWritePactFile();
  }
}
