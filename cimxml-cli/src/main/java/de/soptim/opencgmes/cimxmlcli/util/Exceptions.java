/*
 *    Copyright (c) 2026 SOPTIM AG
 *
 *    Licensed under the Apache License, Version 2.0 (the "License");
 *    you may not use this file except in compliance with the License.
 *    You may obtain a copy of the License at
 *
 *        http://www.apache.org/licenses/LICENSE-2.0
 *
 *    Unless required by applicable law or agreed to in writing, software
 *    distributed under the License is distributed on an "AS IS" BASIS,
 *    WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *    See the License for the specific language governing permissions and
 *    limitations under the License.
 *
 *    SPDX-License-Identifier: Apache-2.0
 */

package de.soptim.opencgmes.cimxmlcli.util;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.FileSystemLoopException;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.util.Optional;

/** Helpers for turning exceptions into messages for the user. */
public final class Exceptions {

  private Exceptions() {}

  /** Returns {@code e} or the first of its causes that is a {@code type}. */
  public static <T extends Throwable> Optional<T> findCause(Throwable e, Class<T> type) {
    for (var cause = e; cause != null; cause = cause.getCause()) {
      if (type.isInstance(cause)) {
        return Optional.of(type.cast(cause));
      }
    }
    return Optional.empty();
  }

  /**
   * Describes an I/O error with its file and reason. The {@code java.nio.file} exceptions often
   * carry only the file as message; their reason is in the type, e.g. {@code /out/igm.jsonld:
   * access denied}.
   */
  public static String describe(IOException e) {
    if (e instanceof FileSystemException fse && fse.getFile() != null) {
      final var file =
          fse.getOtherFile() == null ? fse.getFile() : fse.getFile() + " -> " + fse.getOtherFile();
      return file + ": " + reason(fse);
    }
    return reason(e);
  }

  /** Returns the reason of an I/O error without its file, e.g. {@code access denied}. */
  public static String reason(IOException e) {
    if (!(e instanceof FileSystemException fse)) {
      return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }
    if (fse.getReason() != null) {
      return fse.getReason();
    }
    return switch (fse) {
      case AccessDeniedException ignored -> "access denied";
      case NoSuchFileException ignored -> "no such file or directory";
      case FileAlreadyExistsException ignored -> "already exists";
      case DirectoryNotEmptyException ignored -> "directory not empty";
      case NotDirectoryException ignored -> "not a directory";
      case FileSystemLoopException ignored -> "symbolic link loop";
      default -> fse.getClass().getSimpleName();
    };
  }
}
