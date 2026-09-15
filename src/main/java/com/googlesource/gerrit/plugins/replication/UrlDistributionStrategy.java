// Copyright (C) 2026 The Android Open Source Project
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
// http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

package com.googlesource.gerrit.plugins.replication;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.gerrit.entities.Project;
import com.google.gerrit.entities.Project.NameKey;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.eclipse.jgit.transport.URIish;

/**
 * URL distribution strategy used when a remote has multiple configured URLs.
 *
 * <p>Each enum constant acts as a factory: call {@link #newInstance()} to obtain a stateful
 * executor. Callers (e.g. {@link Destination}) hold the {@link Instance}, while the enum constant
 * itself remains stateless and safe to use in equality checks.
 *
 * <p>Configured via {@code remote.NAME.urlDistribution} in {@code replication.config}.
 */
public enum UrlDistributionStrategy {
  /** Push to all configured URLs. */
  ALL("all") {
    @Override
    public Instance newInstance() {
      return (project, candidates) -> candidates;
    }
  },

  /**
   * Push to one URL at a time, rotating through the list on each push event. Particularly useful
   * when multiple replica hosts share a single backend (likely via NFS): pushing to all URLs would
   * cause redundant writes to the same underlying storage, while round-robin distributes load
   * evenly and ensures each push is executed exactly once. On transport failure {@link
   * Instance#failover} hands the push over to the next URL in the rotation.
   */
  ROUND_ROBIN("roundRobin") {
    @Override
    public Instance newInstance() {
      return new Instance() {
        private final AtomicInteger index = new AtomicInteger();

        @Override
        public List<URIish> urlsToReplicateTo(NameKey project, List<URIish> candidates) {
          if (candidates.isEmpty()) {
            return List.of();
          }
          return List.of(candidates.get(Math.floorMod(index.getAndIncrement(), candidates.size())));
        }

        @Override
        public URIish failover(List<URIish> candidates, URIish failed) {
          if (candidates.size() < 2) {
            return failed;
          }
          for (int attempt = 0; attempt < candidates.size(); attempt++) {
            URIish next = candidates.get(Math.floorMod(index.getAndIncrement(), candidates.size()));
            if (!next.equals(failed)) {
              return next;
            }
          }
          return failed;
        }
      };
    }
  },

  /**
   * Push to exactly one URL, chosen by hashing the project name so that a given project always maps
   * to the same URL. Like {@link #ROUND_ROBIN} this writes each push only once, which matters when
   * the replica hosts share a single backend, but it additionally keeps consecutive updates for one
   * project on the same URL. Because replication tasks are coalesced per (project, URI), rotating
   * URLs would let successive updates for one project run as separate tasks racing against the same
   * backend; pinning the project collapses them into a single task and keeps the receiving host's
   * caches warm.
   *
   * <p>The candidates are sorted before indexing so that the mapping does not depend on the order
   * in which the URLs happen to be configured. Together with {@link Project.NameKey#hashCode()},
   * which is the specified {@link String#hashCode()} of the project name, this makes every host
   * reading the same config agree on the mapping.
   */
  PROJECT_SHARDED("projectSharded") {
    @Override
    public Instance newInstance() {
      return new Instance() {
        @Override
        public List<URIish> urlsToReplicateTo(NameKey project, List<URIish> candidates) {
          if (candidates.isEmpty()) {
            return List.of();
          }
          ImmutableList<URIish> sorted = sortedByUrl(candidates);
          return List.of(sorted.get(Math.floorMod(project.hashCode(), sorted.size())));
        }

        @Override
        public URIish failover(List<URIish> candidates, URIish failed) {
          if (candidates.size() < 2) {
            return failed;
          }
          return nextAfter(candidates, failed);
        }
      };
    }
  },

  /**
   * Push each ref to exactly one URL, chosen by hashing the ref name, so that the refs of one
   * project are spread over all URLs instead of all pinning to one. Prefer this over {@link
   * #PROJECT_SHARDED} when a single project dominates the write traffic of a remote, which {@link
   * #PROJECT_SHARDED} would send to a single URL while leaving the others idle.
   *
   * <p>Unlike the other single-URL strategies this can turn one push event into a task per URL,
   * which gives up the per-(project, URI) coalescing and can split refs that were updated together,
   * such as the patch set and meta refs of a change, over separate pushes.
   *
   * <p>As for {@link #PROJECT_SHARDED} the candidates are sorted before indexing, so that every
   * host reading the same config maps a ref to the same URL.
   */
  REF_SHARDED("refSharded") {
    @Override
    public Instance newInstance() {
      return new Instance() {
        @Override
        public List<URIish> urlsToReplicateTo(NameKey project, List<URIish> candidates) {
          return candidates;
        }

        @Override
        public Set<String> refsToReplicateTo(
            URIish url, Set<String> refNames, List<URIish> candidates) {
          if (candidates.isEmpty() || refNames.contains(PushOne.ALL_REFS)) {
            // A full sync covers the refs of every URL, so each push filters its own below once
            // it knows the refs it covers.
            return refNames;
          }
          ImmutableList<URIish> sorted = sortedByUrl(candidates);
          ImmutableSet.Builder<String> refs = ImmutableSet.builder();
          for (String refName : refNames) {
            if (url.equals(sorted.get(Math.floorMod(refName.hashCode(), sorted.size())))) {
              refs.add(refName);
            }
          }
          return refs.build();
        }

        @Override
        public URIish failover(List<URIish> candidates, URIish failed) {
          if (candidates.size() < 2) {
            return failed;
          }
          return nextAfter(candidates, failed);
        }
      };
    }
  };

  public final String configKey;

  UrlDistributionStrategy(String key) {
    configKey = key;
  }

  /** Creates a new stateful executor for this distribution strategy. */
  public abstract Instance newInstance();

  /**
   * Returns the distribution strategy for the given config value, or {@link #ALL} if the value is
   * unrecognized or absent.
   */
  public static UrlDistributionStrategy fromConfig(String value) {
    return Arrays.stream(values())
        .filter(candidate -> candidate.configKey.equals(value))
        .findFirst()
        .orElse(ALL);
  }

  /** Sorts the candidates so that hash-based indexing into them is the same on every host. */
  private static ImmutableList<URIish> sortedByUrl(List<URIish> candidates) {
    return ImmutableList.sortedCopyOf(Comparator.comparing(URIish::toString), candidates);
  }

  /**
   * Returns the candidate following the failed one, wrapping around, or the failed one if absent.
   */
  private static URIish nextAfter(List<URIish> candidates, URIish failed) {
    ImmutableList<URIish> sorted = sortedByUrl(candidates);
    int failedIndex = sorted.indexOf(failed);
    if (failedIndex < 0) {
      return failed;
    }
    return sorted.get((failedIndex + 1) % sorted.size());
  }

  /**
   * A stateful executor for a {@link UrlDistributionStrategy} strategy.
   *
   * <p>A strategy is asked per reason rather than once for every call site, so that what an
   * operation does when a remote has several URLs is decided here instead of by the callers.
   */
  @FunctionalInterface
  public interface Instance {
    /**
     * Selects the URLs to replicate a project to out of the candidates, which is what pushing its
     * refs, creating it and updating its HEAD all follow.
     *
     * @param project project being replicated, used by project-affine strategies.
     * @param candidates URLs the project could be pushed to.
     * @return the subset of candidates to push to.
     */
    List<URIish> urlsToReplicateTo(Project.NameKey project, List<URIish> candidates);

    /**
     * Selects the URLs to create a project on out of the candidates.
     *
     * <p>Defaults to the URLs the project is replicated to, since its refs have to land somewhere
     * that holds it, and is separate from them so that a strategy can create a project on URLs it
     * would not push every ref to.
     *
     * @param project project being created.
     * @param candidates URLs the project could be created on.
     * @return the subset of candidates to create on.
     */
    default List<URIish> urlsToCreateOn(Project.NameKey project, List<URIish> candidates) {
      return urlsToReplicateTo(project, candidates);
    }

    /**
     * Selects the URLs to delete a project from out of the candidates.
     *
     * <p>Defaults to the URLs the project is replicated to, which is where it was written, and is
     * separate from them so that a strategy can delete from URLs it would not push to.
     *
     * @param project project being deleted.
     * @param candidates URLs the project could be deleted from.
     * @return the subset of candidates to delete from.
     */
    default List<URIish> urlsToDeleteFrom(Project.NameKey project, List<URIish> candidates) {
      return urlsToReplicateTo(project, candidates);
    }

    /**
     * Selects the refs to replicate to one of those URLs, out of the refs an event updated.
     *
     * <p>Defaults to all of them, as the strategies that pick a URL per event have already placed
     * the event. A strategy that shards refs is asked this again when a full sync runs, possibly on
     * another host, so it has to answer from its arguments alone.
     *
     * @param url URL being pushed to.
     * @param refNames refs updated by the event, or {@code PushOne.ALL_REFS} for a full sync.
     * @param candidates every URL the project could be pushed to, so that narrowing a push to some
     *     of them does not move the refs of the others.
     * @return the subset of refs to push to the URL.
     */
    default Set<String> refsToReplicateTo(
        URIish url, Set<String> refNames, List<URIish> candidates) {
      return refNames;
    }

    /**
     * If a push to any URI returned by {@link #urlsToReplicateTo(Project.NameKey, List)} fails,
     * {@link #failover(List, URIish)}} is invoked to select the next URI for retry.
     */
    default URIish failover(List<URIish> candidates, URIish failed) {
      return failed;
    }
  }
}
