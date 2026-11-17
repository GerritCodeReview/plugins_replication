// Copyright (C) 2018 The Android Open Source Project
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

import static com.googlesource.gerrit.plugins.replication.ReplicationQueue.repLog;

import com.google.gerrit.common.Nullable;
import com.google.gerrit.entities.Project;
import java.io.File;
import java.io.IOException;
import org.eclipse.jgit.errors.ConfigInvalidException;
import org.eclipse.jgit.internal.storage.file.FileRepository;
import org.eclipse.jgit.lib.Config;
import org.eclipse.jgit.lib.ConfigConstants;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.lib.StoredConfig;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.transport.URIish;

public class LocalFS implements AdminApi {

  private final URIish uri;

  public LocalFS(URIish uri) {
    this.uri = uri;
  }

  @Override
  public boolean createProject(Project.NameKey project, String head) {
    return createProject(project, head, false);
  }

  @Override
  public boolean createProject(Project.NameKey project, String head, boolean enableRefLog) {
    return createProject(head, enableRefLog, null);
  }

  @Override
  public boolean createProject(Project.NameKey project, String head, @Nullable String gitConfig) {
    return createProject(head, null, gitConfig);
  }

  private boolean createProject(
      String head, @Nullable Boolean enableRefLog, @Nullable String gitConfig) {
    try {
      Config sourceConfig = null;
      FileRepositoryBuilder builder =
          new FileRepositoryBuilder().setGitDir(new File(uri.getPath()));
      if (gitConfig != null && !gitConfig.isBlank()) {
        sourceConfig = new Config();
        sourceConfig.fromText(gitConfig);
        String refStorageFormat =
            sourceConfig.getString(
                ConfigConstants.CONFIG_EXTENSIONS_SECTION,
                null,
                ConfigConstants.CONFIG_KEY_REF_STORAGE);

        // In an existing repository config, an absent extensions.refStorage
        // means the traditional files backend. Do not let the destination's
        // initialization default select a different backend.
        builder.setRefStorageFormat(
            refStorageFormat != null ? refStorageFormat : ConfigConstants.CONFIG_REF_STORAGE_FILES);
      }

      try (Repository repo = builder.build()) {
        repo.create(true /* bare */);

        if (head != null && head.startsWith(Constants.R_REFS)) {
          // It is unclear why the reflog is disabled when updating the HEAD. It has been like that
          // for over a decade and does not cause issues so far.
          // One educated guess is that it follows the default of the git config option
          // core.logAllRefUpdates which is false by default for bare repositories and by default
          // stores reflogs only for repositories which have a working tree.
          RefUpdate u = repo.updateRef(Constants.HEAD);
          u.disableRefLog();
          u.link(head);
        }

        StoredConfig config = repo.getConfig();
        if (sourceConfig != null) {
          config.fromText(sourceConfig.toText());
        }
        // This can be removed once the deprecated createProject API will be removed
        // from AdminAPI
        if (enableRefLog != null) {
          config.setBoolean(
              ConfigConstants.CONFIG_CORE_SECTION,
              null,
              ConfigConstants.CONFIG_KEY_LOGALLREFUPDATES,
              enableRefLog);
        }
        config.save();

        repLog.atInfo().log("Created local repository: %s", uri);
      }
    } catch (IOException | ConfigInvalidException e) {
      repLog.atSevere().withCause(e).log("Error creating local repository %s", uri.getPath());
      return false;
    }
    return true;
  }

  @Override
  public boolean deleteProject(Project.NameKey project) {
    try {
      recursivelyDelete(new File(uri.getPath()));
      repLog.atInfo().log("Deleted local repository: %s", uri);
    } catch (IOException e) {
      repLog.atSevere().withCause(e).log("Error deleting local repository %s:\n", uri.getPath());
      return false;
    }
    return true;
  }

  @Override
  public boolean updateHead(Project.NameKey project, String newHead) {
    try (Repository repo = new FileRepository(uri.getPath())) {
      if (newHead != null) {
        RefUpdate u = repo.updateRef(Constants.HEAD);
        u.link(newHead);
      }
    } catch (IOException e) {
      repLog.atSevere().withCause(e).log(
          "Failed to update HEAD of repository %s to %s", uri.getPath(), newHead);
      return false;
    }
    return true;
  }

  private static void recursivelyDelete(File dir) throws IOException {
    File[] contents = dir.listFiles();
    if (contents != null) {
      for (File d : contents) {
        if (d.isDirectory()) {
          recursivelyDelete(d);
        } else {
          if (!d.delete()) {
            throw new IOException("Failed to delete: " + d.getAbsolutePath());
          }
        }
      }
    }
    if (!dir.delete()) {
      throw new IOException("Failed to delete: " + dir.getAbsolutePath());
    }
  }
}
