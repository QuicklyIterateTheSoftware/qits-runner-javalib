package eu.wohlben.qits.runner.toolkit;

import java.util.List;

/**
 * Where a runner's successor sits on the node's networks (qits-2775): the resolvers it is started
 * with, one {@code --dns} each in order, and the networks it joins after its create and before its
 * start. Decided by the domain at each rollover ({@link RunnerDomain#successorNetworking}), never
 * inherited from the predecessor.
 *
 * <p>No networks is the successor's {@code docker run -d}, byte for byte what it was before. With
 * networks, the successor is a {@code docker create} with the same parameters, one {@code docker
 * network connect} per network in order, then a {@code docker start}: the joins land before its
 * process runs, so it only ever sees docker's embedded DNS (qits-2270). Its own network stays the
 * one it had, so a joined network is never carried to the next rollover: that one asks again.
 *
 * @param dns IP literals, v4 or v6, in order; null is none
 * @param networks names of existing networks, in order; null is none
 */
public record SuccessorNetworking(List<String> dns, List<String> networks) {

  /** No resolvers and no networks: the successor as it was before qits-2090. */
  public static final SuccessorNetworking NONE = new SuccessorNetworking(List.of(), List.of());

  public SuccessorNetworking {
    dns = dns == null ? List.of() : List.copyOf(dns);
    networks = networks == null ? List.of() : List.copyOf(networks);
  }

  /** These resolvers, and no network to join. */
  public static SuccessorNetworking resolvers(List<String> dns) {
    return new SuccessorNetworking(dns, List.of());
  }
}
