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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class XmlSourceBundleTest {

  @Rule
  public TemporaryFolder tmp = new TemporaryFolder();

  @Test
  public void add_xmlFile_createsPathSource() throws Exception {
    var xml = file("model.xml", "<a/>");
    try (var bundle = new XmlSourceBundle()) {
      bundle.add(xml);
      assertEquals(List.of(new PathSource(xml)), bundle.sources());
    }
  }

  @Test
  public void add_extensionIsCaseInsensitive() throws Exception {
    var xml = file("MODEL.XML", "<a/>");
    var zip = zip("ARCHIVE.ZIP", entries("a.xml", "<a/>"));
    try (var bundle = new XmlSourceBundle()) {
      bundle.add(xml).add(zip);
      assertEquals(2, bundle.sources().size());
    }
  }

  @Test
  public void add_returnsSameBundle() throws Exception {
    try (var bundle = new XmlSourceBundle()) {
      assertSame(bundle, bundle.add(file("m.xml", "<a/>")));
      assertSame(bundle, bundle.addAll(List.of()));
    }
  }

  @Test
  public void add_zip_createsSourceForEachXmlEntry() throws Exception {
    var zip = zip("archive.zip",
        entries("a.xml", "<a/>", "readme.txt", "ignored", "sub/b.XML", "<b/>"));
    try (var bundle = new XmlSourceBundle()) {
      bundle.add(zip);

      var sources = bundle.sources();
      assertEquals(2, sources.size());
      assertTrue(sources.stream().allMatch(s -> s instanceof ZipSource));
      assertEquals("a.xml", ((ZipSource) sources.get(0)).zipEntry().getName());
      assertEquals("sub/b.XML", ((ZipSource) sources.get(1)).zipEntry().getName());
      assertEquals("<b/>", read(sources.get(1)));
    }
  }

  @Test
  public void add_otherExtensions_areIgnored() throws Exception {
    try (var bundle = new XmlSourceBundle()) {
      bundle.add(file("notes.txt", "x")).add(file("model.rdf", "<a/>"));
      assertTrue(bundle.sources().isEmpty());
    }
  }

  @Test
  public void addAll_keepsOrderAcrossFilesAndZips() throws Exception {
    var first = file("first.xml", "<first/>");
    var zip = zip("archive.zip", entries("second.xml", "<second/>"));
    var third = file("third.xml", "<third/>");
    try (var bundle = new XmlSourceBundle()) {
      bundle.addAll(List.of(first, zip, third));

      var contents = bundle.sources().stream().map(XmlSourceBundleTest::read).toList();
      assertEquals(List.of("<first/>", "<second/>", "<third/>"), contents);
    }
  }

  @Test
  public void add_missingZip_throwsIOException() {
    var bundle = new XmlSourceBundle();
    var missing = tmp.getRoot().toPath().resolve("missing.zip");
    assertThrows(IOException.class, () -> bundle.add(missing));
  }

  @Test
  public void close_closesZipFiles() throws Exception {
    var zip = zip("archive.zip", entries("a.xml", "<a/>"));
    var bundle = new XmlSourceBundle().add(zip);
    var source = bundle.sources().getFirst();

    bundle.close();

    assertThrows(IllegalStateException.class, source::open);
  }

  @Test
  public void close_canBeCalledTwice() throws Exception {
    var bundle = new XmlSourceBundle().add(zip("archive.zip", entries("a.xml", "<a/>")));
    bundle.close();
    bundle.close();
  }

  @Test
  public void close_withoutResources_doesNothing() throws Exception {
    new XmlSourceBundle().add(file("m.xml", "<a/>")).close();
  }

  // ---------- helpers ----------

  private Path file(String name, String content) throws IOException {
    return Files.writeString(tmp.getRoot().toPath().resolve(name), content);
  }

  private Path zip(String name, Map<String, String> entries) throws IOException {
    var zip = tmp.getRoot().toPath().resolve(name);
    try (var out = new ZipOutputStream(Files.newOutputStream(zip))) {
      for (var entry : entries.entrySet()) {
        out.putNextEntry(new ZipEntry(entry.getKey()));
        out.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
        out.closeEntry();
      }
    }
    return zip;
  }

  private static Map<String, String> entries(String... nameContentPairs) {
    var map = new LinkedHashMap<String, String>();
    for (int i = 0; i < nameContentPairs.length; i += 2) {
      map.put(nameContentPairs[i], nameContentPairs[i + 1]);
    }
    return map;
  }

  private static String read(XmlSource source) {
    try (var in = source.open()) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new RuntimeException(e);
    }
  }
}