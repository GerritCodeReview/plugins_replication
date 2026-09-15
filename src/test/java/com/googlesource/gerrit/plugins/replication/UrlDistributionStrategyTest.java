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

import static com.google.common.truth.Truth.assertThat;

import com.google.common.collect.ImmutableList;
import com.google.gerrit.entities.Project;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import org.eclipse.jgit.transport.URIish;
import org.junit.Test;

public class UrlDistributionStrategyTest {
  private static final Project.NameKey PROJECT = Project.nameKey("some/project");
  private static final Project.NameKey OTHER_PROJECT = Project.nameKey("some/other/project");
  private static final String REF = "refs/heads/branch1";
  private static final Set<String> REFS =
      Set.of(
          REF,
          "refs/heads/branch2",
          "refs/heads/branch3",
          "refs/heads/branch4",
          "refs/heads/branch5",
          "refs/heads/branch6");

  private static ImmutableList<URIish> uris(String... hosts) throws URISyntaxException {
    ImmutableList.Builder<URIish> uris = ImmutableList.builder();
    for (String host : hosts) {
      uris.add(new URIish("git://" + host + "/${name}.git"));
    }
    return uris.build();
  }

  @Test
  public void shouldResolveConfigKeys() {
    assertThat(UrlDistributionStrategy.fromConfig("all")).isEqualTo(UrlDistributionStrategy.ALL);
    assertThat(UrlDistributionStrategy.fromConfig("roundRobin"))
        .isEqualTo(UrlDistributionStrategy.ROUND_ROBIN);
    assertThat(UrlDistributionStrategy.fromConfig("projectSharded"))
        .isEqualTo(UrlDistributionStrategy.PROJECT_SHARDED);
    assertThat(UrlDistributionStrategy.fromConfig("refSharded"))
        .isEqualTo(UrlDistributionStrategy.REF_SHARDED);
  }

  @Test
  public void shouldFallBackToAllForUnknownConfigKey() {
    assertThat(UrlDistributionStrategy.fromConfig("bogus")).isEqualTo(UrlDistributionStrategy.ALL);
    assertThat(UrlDistributionStrategy.fromConfig(null)).isEqualTo(UrlDistributionStrategy.ALL);
  }

  @Test
  public void allShouldSelectEveryCandidate() throws Exception {
    ImmutableList<URIish> candidates = uris("replica1", "replica2", "replica3");
    UrlDistributionStrategy.Instance distributor = UrlDistributionStrategy.ALL.newInstance();

    assertThat(distributor.urlsToReplicateTo(PROJECT, candidates)).isEqualTo(candidates);
  }

  @Test
  public void roundRobinShouldRotateOnConsecutiveSelections() throws Exception {
    ImmutableList<URIish> candidates = uris("replica1", "replica2");
    UrlDistributionStrategy.Instance distributor =
        UrlDistributionStrategy.ROUND_ROBIN.newInstance();

    assertThat(distributor.urlsToReplicateTo(PROJECT, candidates))
        .containsExactly(candidates.get(0));
    assertThat(distributor.urlsToReplicateTo(PROJECT, candidates))
        .containsExactly(candidates.get(1));
    assertThat(distributor.urlsToReplicateTo(PROJECT, candidates))
        .containsExactly(candidates.get(0));
  }

  @Test
  public void roundRobinShouldRotateRegardlessOfProject() throws Exception {
    ImmutableList<URIish> candidates = uris("replica1", "replica2");
    UrlDistributionStrategy.Instance distributor =
        UrlDistributionStrategy.ROUND_ROBIN.newInstance();

    assertThat(distributor.urlsToReplicateTo(PROJECT, candidates))
        .containsExactly(candidates.get(0));
    assertThat(distributor.urlsToReplicateTo(OTHER_PROJECT, candidates))
        .containsExactly(candidates.get(1));
  }

  @Test
  public void projectShardedShouldSelectExactlyOneCandidate() throws Exception {
    ImmutableList<URIish> candidates = uris("replica1", "replica2", "replica3");
    UrlDistributionStrategy.Instance distributor =
        UrlDistributionStrategy.PROJECT_SHARDED.newInstance();

    List<URIish> selected = distributor.urlsToReplicateTo(PROJECT, candidates);

    assertThat(selected).hasSize(1);
    assertThat(candidates).containsAtLeastElementsIn(selected);
  }

  @Test
  public void projectShardedShouldPinProjectToSameCandidateAcrossSelections() throws Exception {
    ImmutableList<URIish> candidates = uris("replica1", "replica2", "replica3");
    UrlDistributionStrategy.Instance distributor =
        UrlDistributionStrategy.PROJECT_SHARDED.newInstance();

    List<URIish> first = distributor.urlsToReplicateTo(PROJECT, candidates);
    for (int i = 0; i < 10; i++) {
      assertThat(distributor.urlsToReplicateTo(PROJECT, candidates)).isEqualTo(first);
    }
  }

  @Test
  public void projectShardedShouldAgreeAcrossInstances() throws Exception {
    ImmutableList<URIish> candidates = uris("replica1", "replica2", "replica3");

    List<URIish> first =
        UrlDistributionStrategy.PROJECT_SHARDED
            .newInstance()
            .urlsToReplicateTo(PROJECT, candidates);
    List<URIish> second =
        UrlDistributionStrategy.PROJECT_SHARDED
            .newInstance()
            .urlsToReplicateTo(PROJECT, candidates);

    assertThat(second).isEqualTo(first);
  }

  @Test
  public void projectShardedShouldIgnoreCandidateOrdering() throws Exception {
    ImmutableList<URIish> candidates =
        uris("replica1", "replica2", "replica3", "replica4", "replica5");
    UrlDistributionStrategy.Instance distributor =
        UrlDistributionStrategy.PROJECT_SHARDED.newInstance();

    List<URIish> expected = distributor.urlsToReplicateTo(PROJECT, candidates);

    List<URIish> shuffled = new ArrayList<>(candidates);
    Random random = new Random(42);
    for (int i = 0; i < 20; i++) {
      Collections.shuffle(shuffled, random);
      assertThat(distributor.urlsToReplicateTo(PROJECT, shuffled)).isEqualTo(expected);
    }
  }

  @Test
  public void projectShardedShouldSpreadProjectsOverAllCandidates() throws Exception {
    ImmutableList<URIish> candidates = uris("replica1", "replica2", "replica3");
    UrlDistributionStrategy.Instance distributor =
        UrlDistributionStrategy.PROJECT_SHARDED.newInstance();

    Set<URIish> selected = new HashSet<>();
    for (int i = 0; i < 100; i++) {
      selected.addAll(distributor.urlsToReplicateTo(Project.nameKey("project" + i), candidates));
    }

    assertThat(selected).containsExactlyElementsIn(candidates);
  }

  @Test
  public void projectShardedShouldSelectOnlyCandidateWhenSingleUrlConfigured() throws Exception {
    ImmutableList<URIish> candidates = uris("replica1");
    UrlDistributionStrategy.Instance distributor =
        UrlDistributionStrategy.PROJECT_SHARDED.newInstance();

    assertThat(distributor.urlsToReplicateTo(PROJECT, candidates)).isEqualTo(candidates);
    assertThat(distributor.urlsToReplicateTo(OTHER_PROJECT, candidates)).isEqualTo(candidates);
  }

  @Test
  public void shouldSelectNothingWhenThereAreNoCandidates() {
    for (UrlDistributionStrategy strategy : UrlDistributionStrategy.values()) {
      assertThat(strategy.newInstance().urlsToReplicateTo(PROJECT, List.of())).isEmpty();
    }
  }

  @Test
  public void shouldCreateAndDeleteAProjectWhereItIsReplicatedTo() throws Exception {
    ImmutableList<URIish> candidates = uris("replica1", "replica2", "replica3");

    // Each strategy creates and deletes where it writes: on every URL for all, on the one URL the
    // others pick. A fresh instance per call keeps the round-robin rotation out of the comparison.
    for (UrlDistributionStrategy strategy : UrlDistributionStrategy.values()) {
      List<URIish> replicated = strategy.newInstance().urlsToReplicateTo(PROJECT, candidates);
      assertThat(strategy.newInstance().urlsToCreateOn(PROJECT, candidates))
          .containsExactlyElementsIn(replicated);
      assertThat(strategy.newInstance().urlsToDeleteFrom(PROJECT, candidates))
          .containsExactlyElementsIn(replicated);
    }
  }

  @Test
  public void shouldReplicateEveryRefToAUrlUnlessItShardsRefs() throws Exception {
    ImmutableList<URIish> candidates = uris("replica1", "replica2", "replica3");

    for (UrlDistributionStrategy strategy :
        List.of(
            UrlDistributionStrategy.ALL,
            UrlDistributionStrategy.ROUND_ROBIN,
            UrlDistributionStrategy.PROJECT_SHARDED)) {
      assertThat(strategy.newInstance().refsToReplicateTo(candidates.get(0), REFS, candidates))
          .containsExactlyElementsIn(REFS);
    }
  }

  @Test
  public void refShardedShouldReplicateEachRefToExactlyOneUrl() throws Exception {
    ImmutableList<URIish> candidates = uris("replica1", "replica2", "replica3");
    UrlDistributionStrategy.Instance distributor =
        UrlDistributionStrategy.REF_SHARDED.newInstance();

    List<String> replicated = new ArrayList<>();
    for (URIish uri : candidates) {
      replicated.addAll(distributor.refsToReplicateTo(uri, REFS, candidates));
    }

    assertThat(replicated).containsExactlyElementsIn(REFS);
  }

  @Test
  public void refShardedShouldMapEachRefToTheSameUrlEverywhere() throws Exception {
    ImmutableList<URIish> candidates = uris("replica1", "replica2", "replica3");
    URIish uri = candidates.get(0);
    Set<String> expected =
        UrlDistributionStrategy.REF_SHARDED.newInstance().refsToReplicateTo(uri, REFS, candidates);

    // No state and no project affinity, so every host answers alike however it lists the URLs.
    List<URIish> shuffled = new ArrayList<>(candidates);
    Random random = new Random(42);
    for (int i = 0; i < 20; i++) {
      Collections.shuffle(shuffled, random);
      assertThat(
              UrlDistributionStrategy.REF_SHARDED
                  .newInstance()
                  .refsToReplicateTo(uri, REFS, shuffled))
          .containsExactlyElementsIn(expected);
    }
  }

  @Test
  public void refShardedShouldSpreadRefsOverAllCandidates() throws Exception {
    ImmutableList<URIish> candidates = uris("replica1", "replica2", "replica3");
    UrlDistributionStrategy.Instance distributor =
        UrlDistributionStrategy.REF_SHARDED.newInstance();

    Set<String> manyRefs = new HashSet<>();
    for (int i = 0; i < 100; i++) {
      manyRefs.add("refs/heads/branch" + i);
    }

    for (URIish uri : candidates) {
      assertThat(distributor.refsToReplicateTo(uri, manyRefs, candidates)).isNotEmpty();
    }
  }

  @Test
  public void refShardedShouldReplicateAFullSyncToEveryCandidate() throws Exception {
    ImmutableList<URIish> candidates = uris("replica1", "replica2", "replica3");
    UrlDistributionStrategy.Instance distributor =
        UrlDistributionStrategy.REF_SHARDED.newInstance();
    Set<String> allRefs = Set.of(PushOne.ALL_REFS);

    assertThat(distributor.urlsToReplicateTo(PROJECT, candidates))
        .containsExactlyElementsIn(candidates);
    for (URIish uri : candidates) {
      assertThat(distributor.refsToReplicateTo(uri, allRefs, candidates))
          .containsExactlyElementsIn(allRefs);
    }
  }

  @Test
  public void refShardedShouldFailoverToAnotherCandidate() throws Exception {
    ImmutableList<URIish> candidates = uris("replica1", "replica2", "replica3");
    UrlDistributionStrategy refSharded = UrlDistributionStrategy.REF_SHARDED;
    UrlDistributionStrategy.Instance distributor = refSharded.newInstance();

    for (URIish failed : candidates) {
      assertThat(distributor.failover(candidates, failed)).isNotEqualTo(failed);
    }

    ImmutableList<URIish> onlyCandidate = uris("replica1");
    assertThat(distributor.failover(onlyCandidate, onlyCandidate.get(0)))
        .isEqualTo(onlyCandidate.get(0));
  }
}
