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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystemException;
import java.nio.file.NoSuchFileException;
import org.junit.Test;

public class ExceptionsTest {

  @Test
  public void describesFileSystemErrorsByTheirType() {
    assertEquals(
        "/out/.igm.jsonld.tmp: access denied",
        Exceptions.describe(new AccessDeniedException("/out/.igm.jsonld.tmp")));
    assertEquals(
        "/in/EQ.xml: no such file or directory",
        Exceptions.describe(new NoSuchFileException("/in/EQ.xml")));
  }

  @Test
  public void prefersTheReasonGivenByTheFileSystem() {
    assertEquals(
        "/a -> /b: Device busy",
        Exceptions.describe(new FileSystemException("/a", "/b", "Device busy")));
  }

  @Test
  public void describesOtherErrorsByTheirMessage() {
    assertEquals(
        "No space left on device", Exceptions.describe(new IOException("No space left on device")));
    assertEquals("IOException", Exceptions.describe(new IOException()));
  }

  @Test
  public void findsWrappedCauses() {
    final var io = new IOException("disk full");
    final var wrapped = new IllegalStateException("writing", new UncheckedIOException(io));

    assertSame(io, Exceptions.findCause(wrapped, IOException.class).orElseThrow());
    assertTrue(Exceptions.findCause(wrapped, OutOfMemoryError.class).isEmpty());
  }
}
