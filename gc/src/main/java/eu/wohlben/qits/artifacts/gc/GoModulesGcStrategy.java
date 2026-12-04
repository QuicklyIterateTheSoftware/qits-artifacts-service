package eu.wohlben.qits.artifacts.gc;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;

/**
 * The platform's own Go modules (qits-3108), on the own engine. A thin binder: the facts and the
 * keep closure are {@link GoModulesGcAdapter}'s and {@link GoKeepClosure}'s.
 *
 * <p>{@code @Singleton} for the report's sake, as every strategy here.
 */
@Singleton
public class GoModulesGcStrategy extends OwnGcStrategy {

  static final String NOTE =
      "go-modules collects a published version only when nothing kept still needs it (qits-3108)."
          + " Kept, in order: a version a go.mod on some repository's main requires; anything the"
          + " go.mod requirements of the kept set reach; and the newest 2 releases per module. If"
          + " the closure cannot be completed, nothing Go is collected that run.";

  @Inject GoModulesGcAdapter modules;

  @Override
  GcTypeAdapter adapter() {
    return modules;
  }

  @Override
  public String note() {
    return NOTE;
  }
}
