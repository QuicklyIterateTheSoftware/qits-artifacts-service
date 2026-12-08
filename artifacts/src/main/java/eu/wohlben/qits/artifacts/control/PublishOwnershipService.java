package eu.wohlben.qits.artifacts.control;

import eu.wohlben.qits.artifacts.persistence.PublishOwnershipRepository;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import java.time.Clock;

/**
 * Which githost repository owns each published coordinate (qits-3549). The publish guard asks it
 * once per claim-bearing publish; nothing else reads or writes the ledger.
 *
 * <p><b>First publish claims.</b> A coordinate nobody owns is claimed by the repository of the
 * first token that carries a {@code repository} claim and publishes it, and is owned by that
 * repository from then on. There is no backfill (see {@code V13__publish_ownership.sql}).
 */
@ApplicationScoped
public class PublishOwnershipService {

  @Inject PublishOwnershipRepository ownerships;

  Clock clock = Clock.systemUTC();

  /**
   * Claims the coordinate for {@code repositoryId} if nobody owns it, and answers its owner — which
   * is {@code repositoryId} itself on a first claim or a repeat publish. Its own transaction, so a
   * claim is committed before the bytes it guards are stored and is never rolled back with them.
   */
  @Transactional(Transactional.TxType.REQUIRES_NEW)
  public String claim(String packageType, String packageName, String repositoryId) {
    return ownerships.claim(packageType, packageName, repositoryId, clock.instant());
  }
}
