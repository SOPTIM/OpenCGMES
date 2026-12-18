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

package de.soptim.opencgmes.cimreader.core.source;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class ZipSourceTest {

  @Rule
  public TemporaryFolder tmp = new TemporaryFolder();

  @Test
  public void open_returnsEntryContent() throws IOException {
    var zip = createZip("<a/>", "<b/>");
    try (var zipFile = new ZipFile(zip.toFile())) {
      var source = new ZipSource(zipFile, zipFile.getEntry("dir/b.xml"));
      try (var in = source.open()) {
        assertArrayEquals("<b/>".getBytes(StandardCharsets.UTF_8), in.readAllBytes());
      }
    }
  }

  @Test
  public void open_canBeCalledRepeatedly() throws IOException {
    var zip = createZip("<a/>", "<b/>");
    try (var zipFile = new ZipFile(zip.toFile())) {
      var source = new ZipSource(zipFile, zipFile.getEntry("a.xml"));
      for (int i = 0; i < 2; i++) {
        try (var in = source.open()) {
          assertEquals("<a/>", new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
      }
    }
  }

  @Test
  public void open_afterZipClosed_fails() throws IOException {
    var zip = createZip("<a/>", "<b/>");
    var zipFile = new ZipFile(zip.toFile());
    var source = new ZipSource(zipFile, zipFile.getEntry("a.xml"));
    zipFile.close();
    assertThrows(IllegalStateException.class, source::open);
  }

  @Test
  public void toString_combinesZipAndEntryName() throws IOException {
    var zip = createZip("<a/>", "<b/>");
    try (var zipFile = new ZipFile(zip.toFile())) {
      var source = new ZipSource(zipFile, zipFile.getEntry("dir/b.xml"));
      assertEquals(zipFile.getName() + "!dir/b.xml", source.toString());
    }
  }

  private Path createZip(String a, String b) throws IOException {
    var zip = tmp.getRoot().toPath().resolve("test.zip");
    try (var out = new ZipOutputStream(Files.newOutputStream(zip))) {
      out.putNextEntry(new ZipEntry("a.xml"));
      out.write(a.getBytes(StandardCharsets.UTF_8));
      out.closeEntry();
      out.putNextEntry(new ZipEntry("dir/b.xml"));
      out.write(b.getBytes(StandardCharsets.UTF_8));
      out.closeEntry();
    }
    return zip;
  }
}