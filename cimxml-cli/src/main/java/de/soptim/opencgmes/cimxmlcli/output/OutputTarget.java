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

package de.soptim.opencgmes.cimxmlcli.output;

import de.soptim.opencgmes.cimxmlcli.util.Exceptions;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.UUID;

/**
 * The output file and its format, derived from the file name.
 *
 * @param path the output file
 * @param gzip whether the file is gzip-compressed ({@code .jsonld.gz})
 */
public record OutputTarget(Path path, boolean gzip) {

  private static final String JSONLD = ".jsonld";
  private static final String JSONLD_GZ = ".jsonld.gz";

  /**
   * Returns the target for {@code path}.
   *
   * @throws IllegalArgumentException if the file name ends neither with {@code .jsonld} nor with
   *     {@code .jsonld.gz}
   */
  public static OutputTarget of(Path path) {
    final var fileName = path.getFileName();
    final var name = fileName == null ? "" : fileName.toString().toLowerCase(Locale.ROOT);
    if (name.endsWith(JSONLD_GZ) && name.length() > JSONLD_GZ.length()) {
      return new OutputTarget(path, true);
    }
    if (name.endsWith(JSONLD) && name.length() > JSONLD.length()) {
      return new OutputTarget(path, false);
    }
    throw new IllegalArgumentException(
        "'" + path + "' must end with " + JSONLD + " or " + JSONLD_GZ);
  }

  /**
   * Checks that the file can be written, before any input is read.
   *
   * @throws IllegalArgumentException if it cannot be written, with the reason
   */
  public void checkWritable() {
    checkWritable(path);
  }

  /** Checks whether a file or directory can be created at this path. */
  public static void checkWritable(Path path) {
    final var file = path.toAbsolutePath();
    if (Files.isDirectory(file)) {
      throw new IllegalArgumentException("'" + path + "' is a directory");
    }
    // The writer creates missing folders; check the nearest existing one
    var dir = file.getParent();
    while (dir != null && Files.notExists(dir)) {
      dir = dir.getParent();
    }
    if (dir == null) {
      return;
    }
    if (!Files.isDirectory(dir)) {
      throw new IllegalArgumentException("'" + dir + "' is not a directory");
    }
    // More reliable than Files.isWritable on mounted volumes and with ACLs
    final var probe = dir.resolve("." + file.getFileName() + "." + UUID.randomUUID() + ".probe");
    try {
      Files.createFile(probe);
      Files.delete(probe);
    } catch (IOException e) {
      throw new IllegalArgumentException(
          "cannot create a file in '" + dir + "': " + Exceptions.reason(e), e);
    }
  }
}
